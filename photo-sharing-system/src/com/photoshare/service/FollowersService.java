package com.photoshare.service;

import com.photoshare.core.Config;
import com.photoshare.core.HttpError;
import com.photoshare.core.MessageQueue;
import com.photoshare.store.InMemoryStores;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "followers management" box (graph DB / Neo4j in the diagram):
 * follow, unfollow, list followers/following, suggest people to follow.
 */
public final class FollowersService {
    public record Suggestion(String userId, int mutual) {}

    private final InMemoryStores db;
    private final MessageQueue mq;
    private final Config config;
    private final Monitor monitor;

    public FollowersService(InMemoryStores db, MessageQueue mq, Config config, Monitor monitor) {
        this.db = db;
        this.mq = mq;
        this.config = config;
        this.monitor = monitor;
    }

    public Set<String> followersOf(String userId) { return db.followersOf(userId); }

    public Set<String> followingOf(String userId) { return db.followingOf(userId); }

    public boolean isFollowing(String a, String b) { return db.followingOf(a).contains(b); }

    /** "Popular" accounts (the celebrity note in the diagram) skip fan-out on write. */
    public boolean isCelebrity(String userId) { return db.followersOf(userId).size() >= config.celebrityThreshold; }

    public synchronized void follow(String userId, String targetId) {
        if (userId.equals(targetId)) throw new HttpError(400, "You can't follow yourself");
        if (!db.users.containsKey(targetId)) throw new HttpError(404, "User not found");
        if (!db.followingOf(userId).add(targetId)) return; // already following
        db.followersOf(targetId).add(userId);
        mq.publish("user.followed", Map.of("userId", userId, "targetId", targetId));
        monitor.activity(userId, "follow", Map.of("targetId", targetId));
    }

    public synchronized void unfollow(String userId, String targetId) {
        if (!db.followingOf(userId).remove(targetId)) return;
        db.followersOf(targetId).remove(userId);
        mq.publish("user.unfollowed", Map.of("userId", userId, "targetId", targetId));
        monitor.activity(userId, "unfollow", Map.of("targetId", targetId));
    }

    /** Friends-of-friends ranked by mutual connections, padded with the most-followed users. */
    public List<Suggestion> suggestions(String userId, int limit) {
        Set<String> mine = db.followingOf(userId);
        Map<String, Integer> score = new HashMap<>();
        for (String friend : mine) {
            for (String fof : db.followingOf(friend)) {
                if (!fof.equals(userId) && !mine.contains(fof)) score.merge(fof, 1, Integer::sum);
            }
        }
        List<Suggestion> out = new ArrayList<>();
        score.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> out.add(new Suggestion(e.getKey(), e.getValue())));
        if (out.size() < limit) {
            db.users.keySet().stream()
                    .filter(id -> !id.equals(userId) && !mine.contains(id) && !score.containsKey(id))
                    .sorted(Comparator.comparingInt((String id) -> db.followersOf(id).size()).reversed())
                    .forEach(id -> out.add(new Suggestion(id, 0)));
        }
        return out.subList(0, Math.min(limit, out.size()));
    }

    public Map<String, Object> counts(String userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("followers", db.followersOf(userId).size());
        m.put("following", db.followingOf(userId).size());
        m.put("popular", isCelebrity(userId));
        return m;
    }
}
