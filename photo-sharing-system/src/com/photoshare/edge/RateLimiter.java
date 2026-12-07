package com.photoshare.edge;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Token-bucket rate limiter keyed by client IP ("Rate Limiter" in the diagram). */
public final class RateLimiter {
    public record Decision(boolean allowed, int remaining, long retryAfterSec) {}

    private static final class Bucket {
        double tokens;
        long last;
        Bucket(double tokens, long last) { this.tokens = tokens; this.last = last; }
    }

    private final double capacity;
    private final double refillPerSec;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(double capacity, double refillPerSec) {
        this.capacity = capacity;
        this.refillPerSec = refillPerSec;
    }

    public Decision take(String key) {
        long now = System.currentTimeMillis();
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(capacity, now));
        synchronized (b) {
            b.tokens = Math.min(capacity, b.tokens + (now - b.last) / 1000.0 * refillPerSec);
            b.last = now;
            if (b.tokens >= 1) {
                b.tokens -= 1;
                return new Decision(true, (int) b.tokens, 0);
            }
            return new Decision(false, 0, (long) Math.ceil((1 - b.tokens) / refillPerSec));
        }
    }
}
