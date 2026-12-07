package com.photoshare.store;

import com.photoshare.core.Json.JsonSerializable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Plain data types stored in the in-memory "databases". */
public final class Models {
    private Models() {}

    /** Row in the "SQL" users table. */
    public static final class User {
        public final String id;
        public final String email;
        public final String accountName;
        public final String salt;
        public final String passwordHash;
        public final long createdAt;
        public volatile boolean verified;

        public User(String id, String email, String accountName, String salt, String passwordHash, long createdAt) {
            this.id = id;
            this.email = email;
            this.accountName = accountName;
            this.salt = salt;
            this.passwordHash = passwordHash;
            this.createdAt = createdAt;
        }

        /** Safe public view: never includes the hash or salt. */
        public Map<String, Object> toPublic(boolean includeEmail) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("accountName", accountName);
            if (includeEmail) m.put("email", email);
            m.put("verified", verified);
            m.put("createdAt", createdAt);
            return m;
        }
    }

    public record RefreshToken(String userId, long expiresAt) {}

    /** Object in the "S3" bucket. */
    public record S3Object(byte[] body, String contentType) {}

    public record ImageRef(String key, String url, String contentType, long size, String name) implements JsonSerializable {
        public Object toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("url", url);
            m.put("contentType", contentType);
            m.put("size", size);
            m.put("name", name);
            return m;
        }
    }

    /** Document in the "MongoDB" posts collection: { userId, s3 urls, ... }. */
    public record Post(String id, String userId, String caption, String category, List<ImageRef> images, long createdAt)
            implements JsonSerializable {
        public Object toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("userId", userId);
            m.put("caption", caption);
            m.put("category", category);
            m.put("images", images);
            m.put("createdAt", createdAt);
            return m;
        }
    }

    /** Entry in a precomputed "Redis" timeline. */
    public record TimelineEntry(String postId, long createdAt) {}

    public record Email(String to, String subject, String body, String link, long sentAt) implements JsonSerializable {
        public Object toJson() {
            return Map.of("to", to, "subject", subject, "body", body, "link", link, "sentAt", sentAt);
        }
    }
}
