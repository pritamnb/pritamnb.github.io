package com.photoshare.edge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entry point for every request: User -> Load Balancer -> API Gateway.
 * Applies the per-IP rate limit, then hands the request to the next gateway
 * instance round-robin. The instances live in this one process; the point is the shape.
 */
public final class LoadBalancer implements HttpHandler {
    public interface StatsSource {
        Map<String, Object> stats();
    }

    private final List<ApiGateway> instances;
    private final RateLimiter limiter;
    private final AtomicInteger next = new AtomicInteger();
    private final Map<String, AtomicLong> hits = new LinkedHashMap<>();
    private final AtomicLong rateLimited = new AtomicLong();

    public LoadBalancer(List<ApiGateway> instances, RateLimiter limiter) {
        this.instances = instances;
        this.limiter = limiter;
        for (ApiGateway g : instances) hits.put(g.instanceId, new AtomicLong());
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        RateLimiter.Decision d = limiter.take(ip);
        ex.getResponseHeaders().set("X-RateLimit-Remaining", String.valueOf(d.remaining()));
        if (!d.allowed()) {
            rateLimited.incrementAndGet();
            ex.getRequestBody().close();
            ApiGateway.write(ex, Response.json(429, Map.of("error", "Too many requests"))
                    .header("Retry-After", String.valueOf(d.retryAfterSec())));
            return;
        }
        ApiGateway target = instances.get(Math.floorMod(next.getAndIncrement(), instances.size()));
        hits.get(target.instanceId).incrementAndGet();
        target.handle(ex);
    }

    public Map<String, Object> stats() {
        Map<String, Object> h = new LinkedHashMap<>();
        hits.forEach((k, v) -> h.put(k, v.get()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy", "round-robin");
        m.put("hits", h);
        m.put("rateLimited", rateLimited.get());
        return m;
    }
}
