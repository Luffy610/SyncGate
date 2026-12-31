package in.syncgate.api.common;

import java.security.SecureRandom;
import java.util.UUID;

/** Time-ordered UUIDs (ADR-0011): sortable, unique across devices. */
public final class Uuid7 {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static long lastMs = -1L;
    private static int sequence = 0;

    private Uuid7() {}

    public static UUID next() {
        return next(System.currentTimeMillis());
    }

    public static synchronized UUID next(long epochMillis) {
        if (epochMillis == lastMs) {
            sequence = (sequence + 1) & 0x0FFF;
            if (sequence == 0) {
                epochMillis++;
            }
        } else if (epochMillis > lastMs) {
            sequence = RANDOM.nextInt(256); // leave plenty of monotonic headroom within the millisecond
        } else {
            sequence = (sequence + 1) & 0x0FFF;
        }
        lastMs = Math.max(lastMs, epochMillis);
        byte[] r = new byte[8];
        RANDOM.nextBytes(r);
        long msb = (lastMs & 0xFFFFFFFFFFFFL) << 16;
        msb |= 0x7000L | (sequence & 0x0FFFL);
        long lsb = 0L;
        for (int i = 0; i < 8; i++) {
            lsb = (lsb << 8) | (r[i] & 0xFFL);
        }
        lsb = (lsb & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }
}
