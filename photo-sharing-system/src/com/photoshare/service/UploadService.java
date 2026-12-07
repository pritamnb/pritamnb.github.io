package com.photoshare.service;

import com.photoshare.core.Config;
import com.photoshare.core.HttpError;
import com.photoshare.core.MessageQueue;
import com.photoshare.store.InMemoryStores;
import com.photoshare.store.Models.ImageRef;
import com.photoshare.store.Models.Post;
import com.photoshare.store.Models.S3Object;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * "upload service" + "CRUD service" boxes.
 * Image bytes go to "S3"; the post document (userId + S3 urls) goes to "MongoDB";
 * then a post.created event is published for the fan-out workers.
 */
public final class UploadService {
    public static final List<String> CATEGORIES = List.of("food", "travel", "nature", "people", "pets", "art", "other");

    /** One file from the request, before validation. */
    public record IncomingImage(String name, String declaredType, String base64Data) {}

    private record Validated(byte[] body, String type, String ext, String name) {}

    /** Strictly increasing timestamps, so the timeline's "before" cursor never skips same-millisecond posts. */
    private final AtomicLong lastCreatedAt = new AtomicLong();
    private final InMemoryStores db;
    private final MessageQueue mq;
    private final Config config;
    private final Monitor monitor;

    public UploadService(InMemoryStores db, MessageQueue mq, Config config, Monitor monitor) {
        this.db = db;
        this.mq = mq;
        this.config = config;
        this.monitor = monitor;
    }

    public Post createPost(String userId, String caption, String category, List<IncomingImage> images) {
        caption = caption == null ? "" : caption.trim();
        if (caption.length() > 500) caption = caption.substring(0, 500);
        category = category == null || category.isBlank() ? "other" : category.toLowerCase();
        if (!CATEGORIES.contains(category)) throw new HttpError(400, "Category must be one of: " + String.join(", ", CATEGORIES));
        if (images == null || images.isEmpty()) throw new HttpError(400, "At least one image is required");
        if (images.size() > config.maxImagesPerPost) throw new HttpError(400, "At most " + config.maxImagesPerPost + " images per post");

        // Validate every file before storing anything, so one bad file doesn't leave half a post behind.
        List<Validated> files = new ArrayList<>();
        for (int i = 0; i < images.size(); i++) files.add(validate(i + 1, images.get(i)));

        String postId = UUID.randomUUID().toString();
        long createdAt = lastCreatedAt.updateAndGet(prev -> Math.max(prev + 1, System.currentTimeMillis()));
        List<ImageRef> refs = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            Validated f = files.get(i);
            String key = userId + "/" + postId + "/" + i + "." + f.ext();
            db.s3.put(key, new S3Object(f.body(), f.type()));
            refs.add(new ImageRef(key, "/s3/" + key, f.type(), f.body().length, f.name()));
        }

        Post post = new Post(postId, userId, caption, category, List.copyOf(refs), createdAt);
        db.posts.put(postId, post);
        db.postIdsOf(userId).add(postId);

        mq.publish("post.created", Map.of("postId", postId, "userId", userId, "createdAt", createdAt));
        monitor.activity(userId, "upload", Map.of("postId", postId, "images", refs.size()));
        return post;
    }

    private Validated validate(int n, IncomingImage img) {
        String declared = img.declaredType() == null ? "" : img.declaredType();
        if (declared.startsWith("video/")) throw new HttpError(415, "Image " + n + ": videos are not allowed");
        String data = img.base64Data() == null ? "" : img.base64Data().replaceFirst("^data:[^,]*,", "");
        // Rough size check before decoding so a huge payload isn't decoded just to be rejected.
        if (data.length() / 4L * 3 > config.maxImageBytes + 3) throw tooBig(n, data.length() / 4L * 3);
        byte[] body;
        try {
            body = Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, "Image " + n + ": data is not valid base64");
        }
        if (body.length == 0) throw new HttpError(400, "Image " + n + ": empty file");
        if (body.length > config.maxImageBytes) throw tooBig(n, body.length);
        String[] kind = sniff(body);
        if (kind == null) throw new HttpError(415, "Image " + n + ": only JPEG, PNG, GIF or WebP images are allowed");
        String name = img.name() == null || img.name().isBlank() ? "image-" + n : img.name();
        return new Validated(body, kind[0], kind[1], name.length() > 120 ? name.substring(0, 120) : name);
    }

    private HttpError tooBig(int n, long bytes) {
        return new HttpError(413, String.format("Image %d: %.1fMB exceeds the %dMB limit", n, bytes / 1048576.0, config.maxImageBytes / 1048576));
    }

    /** Decide the type from the bytes themselves; the client's mime type is never trusted. */
    static String[] sniff(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff) return new String[]{"image/jpeg", "jpg"};
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a};
        if (b.length >= 8 && Arrays.equals(Arrays.copyOf(b, 8), png)) return new String[]{"image/png", "png"};
        if (b.length >= 6) {
            String head = new String(b, 0, 6, StandardCharsets.ISO_8859_1);
            if (head.equals("GIF87a") || head.equals("GIF89a")) return new String[]{"image/gif", "gif"};
        }
        if (b.length >= 12 && new String(b, 0, 4, StandardCharsets.ISO_8859_1).equals("RIFF")
                && new String(b, 8, 4, StandardCharsets.ISO_8859_1).equals("WEBP")) return new String[]{"image/webp", "webp"};
        return null;
    }

    public Post getPost(String postId) {
        Post p = postId == null ? null : db.posts.get(postId);
        if (p == null) throw new HttpError(404, "Post not found");
        return p;
    }

    public void deletePost(String userId, String postId) {
        Post post = getPost(postId);
        if (!post.userId().equals(userId)) throw new HttpError(403, "You can only delete your own posts");
        for (ImageRef img : post.images()) db.s3.remove(img.key());
        db.posts.remove(postId);
        db.postIdsOf(userId).remove(postId);
        mq.publish("post.deleted", Map.of("postId", postId, "userId", userId));
        monitor.activity(userId, "delete-post", Map.of("postId", postId));
    }

    /** Latest posts by one user, newest first. */
    public List<Post> postsByUser(String userId, int limit) {
        List<String> ids = new ArrayList<>(db.postIdsOf(userId));
        List<Post> out = new ArrayList<>();
        for (int i = ids.size() - 1; i >= 0 && out.size() < limit; i--) {
            Post p = db.posts.get(ids.get(i));
            if (p != null) out.add(p);
        }
        return out;
    }

    public S3Object getObject(String key) {
        return db.s3.get(key);
    }
}
