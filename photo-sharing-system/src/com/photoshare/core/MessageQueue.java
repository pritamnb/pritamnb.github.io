package com.photoshare.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * In-process stand-in for Kafka / SQS.
 * publish() is fire-and-forget; consumers run on a worker thread. A consumer that
 * throws is retried with linear backoff, then the message goes to the dead-letter queue.
 */
public final class MessageQueue {
    public record Message(String id, String topic, Map<String, Object> payload, long publishedAt) {}

    private record Subscriber(String name, Consumer<Map<String, Object>> handler) {}

    private final Map<String, List<Subscriber>> subscribers = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> dlq = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "mq-worker");
        t.setDaemon(true);
        return t;
    });
    private final int maxAttempts;
    private final long retryDelayMs;

    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong retried = new AtomicLong();
    private final Map<String, AtomicLong> byTopic = new ConcurrentHashMap<>();

    public MessageQueue(int maxAttempts, long retryDelayMs) {
        this.maxAttempts = maxAttempts;
        this.retryDelayMs = retryDelayMs;
    }

    public void subscribe(String topic, String consumerName, Consumer<Map<String, Object>> handler) {
        subscribers.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(new Subscriber(consumerName, handler));
    }

    public String publish(String topic, Map<String, Object> payload) {
        Message msg = new Message(UUID.randomUUID().toString(), topic, Map.copyOf(payload), System.currentTimeMillis());
        published.incrementAndGet();
        byTopic.computeIfAbsent(topic, k -> new AtomicLong()).incrementAndGet();
        for (Subscriber s : subscribers.getOrDefault(topic, List.of())) schedule(s, msg, 1, 0);
        return msg.id();
    }

    private void schedule(Subscriber sub, Message msg, int attempt, long delayMs) {
        pending.incrementAndGet();
        workers.schedule(() -> {
            try {
                sub.handler().accept(msg.payload());
                delivered.incrementAndGet();
            } catch (RuntimeException e) {
                if (attempt < maxAttempts) {
                    retried.incrementAndGet();
                    log("%s failed on %s (attempt %d): %s; retrying", sub.name(), msg.topic(), attempt, e.getMessage());
                    schedule(sub, msg, attempt + 1, retryDelayMs * attempt);
                } else {
                    Map<String, Object> dead = new LinkedHashMap<>();
                    dead.put("id", msg.id());
                    dead.put("topic", msg.topic());
                    dead.put("consumer", sub.name());
                    dead.put("attempts", attempt);
                    dead.put("error", e.getMessage());
                    dead.put("failedAt", System.currentTimeMillis());
                    dlq.add(dead);
                    log("%s gave up on %s after %d attempts -> DLQ", sub.name(), msg.topic(), attempt);
                }
            } finally {
                pending.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    /** Blocks until every queued delivery (including retries) has finished. Used by tests. */
    public void drain() {
        try {
            while (pending.get() > 0) Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("published", published.get());
        m.put("delivered", delivered.get());
        m.put("retried", retried.get());
        m.put("pending", pending.get());
        m.put("dlqSize", dlq.size());
        Map<String, Object> topics = new LinkedHashMap<>();
        byTopic.forEach((k, v) -> topics.put(k, v.get()));
        m.put("byTopic", topics);
        List<Map<String, Object>> recent = new ArrayList<>(dlq);
        m.put("dlq", recent.subList(Math.max(0, recent.size() - 20), recent.size()));
        return m;
    }

    private static void log(String fmt, Object... args) {
        System.out.println("[mq] " + String.format(fmt, args));
    }
}
