package in.syncgate.api.security;

import in.syncgate.api.config.SyncgateProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Sliding-window limiter for the sign-in style endpoints, per client address.
 * It is a second line of defence behind the per-account PIN lockout, and it
 * also stops cheap request floods against the Argon2 hashing.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    static final int LIMIT = 30;
    static final Duration WINDOW = Duration.ofMinutes(1);
    private static final int PRUNE_THRESHOLD = 1_000;

    private final boolean trustProxy;
    private final ConcurrentHashMap<String, Deque<Long>> hits = new ConcurrentHashMap<>();
    private final AtomicLong lastPrune = new AtomicLong(0);

    public RateLimitFilter(SyncgateProperties props) {
        this.trustProxy = props.security().trustProxy();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !(uri.startsWith("/api/v1/auth/") || uri.equals("/api/v1/licence/activate")
                || uri.equals("/api/v1/backups/restore"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long now = System.currentTimeMillis();
        long cutoff = now - WINDOW.toMillis();
        String clientIp = clientAddress(request);
        Deque<Long> window = hits.computeIfAbsent(clientIp, k -> new ArrayDeque<>());
        boolean limited;
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() < cutoff) {
                window.pollFirst();
            }
            limited = window.size() >= LIMIT;
            if (!limited) {
                window.addLast(now);
            }
        }
        maybePrune(now, cutoff);
        if (limited) {
            response.setStatus(429);
            response.setHeader("Retry-After", "60");
            response.setContentType("application/json");
            response.getWriter().write("{\"code\":\"RATE_LIMITED\",\"message\":\"Too many requests\",\"details\":{}}");
            return;
        }
        chain.doFilter(request, response);
    }

    private String clientAddress(HttpServletRequest request) {
        if (trustProxy) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                int comma = forwarded.indexOf(',');
                String first = (comma >= 0 ? forwarded.substring(0, comma) : forwarded).strip();
                if (!first.isEmpty()) {
                    return first;
                }
            }
        }
        return request.getRemoteAddr();
    }

    private void maybePrune(long now, long cutoff) {
        long prev = lastPrune.get();
        if (hits.size() <= PRUNE_THRESHOLD && now - prev < WINDOW.toMillis()) {
            return;
        }
        if (!lastPrune.compareAndSet(prev, now)) {
            return;
        }
        hits.entrySet().removeIf(entry -> {
            Deque<Long> q = entry.getValue();
            synchronized (q) {
                Long newest = q.peekLast();
                return newest == null || newest < cutoff;
            }
        });
    }
}
