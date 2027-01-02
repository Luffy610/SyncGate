package in.syncgate.api.security;

import in.syncgate.api.domain.Role;
import in.syncgate.api.user.UserService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * While no owner exists the setup wizard has to call the API before any admin
 * user exists, using its provisioned device key token. Only a caller carrying
 * a valid {@code DEVICE} token is granted the narrow SETUP capability set.
 * Once the owner is created the window closes for good.
 */
@Component
public class SetupWindowFilter extends OncePerRequestFilter {

    private final UserService users;

    public SetupWindowFilter(UserService users) {
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Caller caller = Caller.current();
        if (caller != null && caller.role() == Role.DEVICE
                && request.getRequestURI().startsWith("/api/") && !users.ownerExists()) {
            SecurityContextHolder.getContext().setAuthentication(new SetupAuthentication());
        }
        chain.doFilter(request, response);
    }
}
