package com.photoshare.service;

import com.photoshare.core.Config;
import com.photoshare.core.MessageQueue;
import com.photoshare.store.InMemoryStores;
import com.photoshare.store.Models.Post;
import com.photoshare.store.Models.TimelineEntry;
import com.photoshare.store.Models.User;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Timeline service with the hybrid fan-out from the diagram.
 *
 * <ul>
 *   <li><b>Fan-out on write</b>: when a normal user posts, a queue worker pushes the post id
 *       into each follower's precomputed timeline in "Redis".</li>
 *   <li><b>Fan-out on read</b>: posts from popular accounts (followers &gt;= celebrityThreshold)
 *       are not pushed; they're pulled from "MongoDB" and merged at read time, so one
 *       celebrity post doesn't cause millions of writes.</li>
 * </ul>
 */
public final class TimelineService {
    private final InMemoryStores db;
    private final Config config;
    private final FollowersService followers;
    private final UploadService uploads;
    private final AuthService auth;
    private final Monitor monitor;

    private final AtomicLong fanoutWrites = new AtomicLong();
    private final AtomicLong skippedPopularPosts = new AtomicLong();

    public TimelineService(InMemoryStores db, MessageQueue mq, Config config, FollowersService followers,
                           UploadService uploads, AuthService auth, Monitor monitor) {
        this.db = db;
        this.config = config;
        this.followers = followers;
        this.uploads = uploads;
        this.auth = auth;
        this.monitor = monitor;

        // Fan-out write worker
        mq.subscribe("post.created", "fanout-write", p -> {
            String authorId = (String) p.get("userId");
            TimelineEntry entry = new TimelineEntry((String) p.get("postId"), ((Number) p.get("createdAt")).longValue());
            push(authorId, entry); // your own posts appear in your own timeline
            if (followers.isCelebrity(authorId)) {
                skippedPopularPosts.incrementAndGet();
                return;
            }
            for (String followerId : followers.followersOf(authorId)) {
                push(followerId, entry);
                fanoutWrites.incrementAndGet();
            }
        });

        // When you follow a normal user, backfill their recent posts. Popular users are pulled at read time.
        mq.subscribe("user.followed", "timeline-backfill", p -> {
            String targetId = (String) p.get("targetId");
            if (followers.isCelebrity(targetId)) return;
            for (Post post : uploads.postsByUser(targetId, 20)) push((String) p.get("userId"), new TimelineEntry(post.id(), post.createdAt()));
        });

        mq.subscribe("user.unfollowed", "timeline-prune", p -> {
            String targetId = (String) p.get("targetId");
            List<TimelineEntry> list = db.timelines.get((String) p.get("userId"));
            if (list == null) return;
            synchronized (list) {
                list.removeIf(e -> {
                    Post post = db.posts.get(e.postId());
                    return post == null || post.userId().equals(targetId);
                });
            }
        });
    }

    private void push(String userId, TimelineEntry entry) {
        List<TimelineEntry> list = db.timelines.computeIfAbsent(userId, k -> new ArrayList<>());
        synchronized (list) {
            for (TimelineEntry e : list) if (e.postId().equals(entry.postId())) return;
            int i = 0;
            while (i < list.size() && list.get(i).createdAt() > entry.createdAt()) i++; // keep newest first
            list.add(i, entry);
            while (list.size() > config.maxTimelineEntries) list.remove(list.size() - 1);
        }
    }

    /** GET /v1/timeline?limit=20&amp;before=&lt;timestamp&gt; */
    public Map<String, Object> read(String userId, int limit, long before) {
        limit = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
        long cutoff = before <= 0 ? Long.MAX_VALUE : before;

        Map<String, Long> candidates = new HashMap<>();
        List<TimelineEntry> pushed = db.timelines.get(userId);
        if (pushed != null) synchronized (pushed) { for (TimelineEntry e : pushed) candidates.put(e.postId(), e.createdAt()); }

        // Fan-out read: pull posts from popular accounts this user follows.
        for (String followedId : followers.followingOf(userId)) {
            if (!followers.isCelebrity(followedId)) continue;
            for (Post p : uploads.postsByUser(followedId, config.maxTimelineEntries)) candidates.put(p.id(), p.createdAt());
        }

        List<Map<String, Object>> items = new ArrayList<>();
        candidates.entrySet().stream()
                .filter(e -> e.getValue() < cutoff)
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> db.posts.get(e.getKey()))
                .filter(p -> p != null) // deleted posts are dropped lazily here
                .limit(limit)
                .forEach(p -> items.add(withAuthor(p)));

        monitor.activity(userId, "read-timeline");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("nextBefore", items.size() == limit ? items.get(items.size() - 1).get("createdAt") : null);
        return m;
    }

    public Map<String, Object> withAuthor(Post p) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) p.toJson());
        User author = auth.findUser(p.userId());
        m.put("author", author == null ? "unknown" : author.accountName);
        return m;
    }

    public Map<String, Object> stats() {
        return Map.of("fanoutWrites", fanoutWrites.get(), "skippedPopularPosts", skippedPopularPosts.get());
    }
}
