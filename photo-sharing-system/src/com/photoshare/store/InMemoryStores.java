package com.photoshare.store;

import com.photoshare.store.Models.Email;
import com.photoshare.store.Models.Post;
import com.photoshare.store.Models.RefreshToken;
import com.photoshare.store.Models.S3Object;
import com.photoshare.store.Models.TimelineEntry;
import com.photoshare.store.Models.User;

import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory stand-ins for every datastore in the diagram. Nothing touches disk
 * or the network: stop the process and everything is gone.
 *
 * <pre>
 *   SQL      -> users, unique indexes, email verifications, refresh tokens
 *   MongoDB  -> post documents (postId -> { userId, s3 urls, ... })
 *   AWS S3   -> raw image bytes (objectKey -> byte[])
 *   Redis    -> precomputed timelines (userId -> [postId, createdAt] newest first)
 *   Neo4j    -> follower graph as adjacency sets
 * </pre>
 */
public final class InMemoryStores {
    // ---- "SQL" ----
    public final Map<String, User> users = new ConcurrentHashMap<>();
    public final Map<String, String> usersByEmail = new ConcurrentHashMap<>();       // unique index
    public final Map<String, String> usersByAccountName = new ConcurrentHashMap<>(); // lower(name) -> id
    public final Map<String, String> emailVerifications = new ConcurrentHashMap<>(); // token -> userId
    public final Map<String, RefreshToken> refreshTokens = new ConcurrentHashMap<>();

    // ---- "MongoDB" ----
    public final Map<String, Post> posts = new ConcurrentHashMap<>();
    public final Map<String, List<String>> postsByUser = new ConcurrentHashMap<>();  // oldest first

    // ---- "S3" ----
    public final Map<String, S3Object> s3 = new ConcurrentHashMap<>();

    // ---- "Redis" ----
    public final Map<String, List<TimelineEntry>> timelines = new ConcurrentHashMap<>();

    // ---- "Neo4j" ----
    public final Map<String, Set<String>> following = new ConcurrentHashMap<>();
    public final Map<String, Set<String>> followers = new ConcurrentHashMap<>();

    // ---- fake mail server ----
    public final Deque<Email> outbox = new ConcurrentLinkedDeque<>();

    public List<String> postIdsOf(String userId) {
        return postsByUser.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>());
    }

    public Set<String> followingOf(String userId) {
        return following.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet());
    }

    public Set<String> followersOf(String userId) {
        return followers.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet());
    }
}
