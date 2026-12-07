package com.photoshare.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/** "Monitoring" box from the diagram (AKHQ / Grafana / user activity logs), all in memory. */
public final class Monitor {
    private final long startedAt = System.currentTimeMillis();
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong totalLatencyMs = new AtomicLong();
    private final Map<String, AtomicLong> byRoute = new ConcurrentHashMap<>();
    private final Map<Integer, AtomicLong> byStatus = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Map<String, Object>> activities = new ConcurrentLinkedDeque<>();

    public void request(String route, int status, long ms) {
        total.incrementAndGet();
        totalLatencyMs.addAndGet(ms);
        byRoute.computeIfAbsent(route, k -> new AtomicLong()).incrementAndGet();
        byStatus.computeIfAbsent(status, k -> new AtomicLong()).incrementAndGet();
    }

    public void activity(String userId, String action, Map<String, Object> details) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("at", System.currentTimeMillis());
        a.put("userId", userId);
        a.put("action", action);
        if (details != null && !details.isEmpty()) a.put("details", details);
        activities.addLast(a);
        while (activities.size() > 500) activities.pollFirst();
    }

    public void activity(String userId, String action) {
        activity(userId, action, null);
    }

    public List<Map<String, Object>> recentActivity(int n) {
        List<Map<String, Object>> all = new ArrayList<>(activities);
        Collections.reverse(all);
        return all.subList(0, Math.min(n, all.size()));
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> req = new LinkedHashMap<>();
        long t = total.get();
        req.put("total", t);
        req.put("avgLatencyMs", t == 0 ? 0 : Math.round(totalLatencyMs.get() * 100.0 / t) / 100.0);
        Map<String, Object> routes = new TreeMap<>();
        byRoute.forEach((k, v) -> routes.put(k, v.get()));
        req.put("byRoute", routes);
        Map<String, Object> statuses = new TreeMap<>();
        byStatus.forEach((k, v) -> statuses.put(String.valueOf(k), v.get()));
        req.put("byStatus", statuses);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uptimeSec", (System.currentTimeMillis() - startedAt) / 1000);
        m.put("requests", req);
        return m;
    }
}
