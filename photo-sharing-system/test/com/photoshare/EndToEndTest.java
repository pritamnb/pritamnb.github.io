package com.photoshare;

import com.photoshare.core.Config;
import com.photoshare.core.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * End-to-end test that boots the real server on a random port and drives it over HTTP.
 * No test framework needed: run with `./test.sh`. Exits non-zero on the first failure.
 */
public final class EndToEndTest {
    // 1x1 transparent PNG
    static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";
    static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    static String base;
    static App app;
    static int passed = 0;

    record Res(int status, Map<String, Object> body, String raw, HttpResponse<byte[]> http) {}

    public static void main(String[] args) throws Exception {
        Config config = new Config();
        config.port = 0;
        config.celebrityThreshold = 3;
        config.rateLimitCapacity = 10_000;
        app = new App(config, Path.of("public"));
        app.start();
        base = "http://localhost:" + app.port();
        try {
            run();
            rateLimiterTest();
            System.out.println("\nALL " + passed + " CHECKS PASSED");
        } finally {
            app.stop();
        }
    }

    static void run() throws Exception {
        // ---------- register + email verification via queue ----------
        Res r = post("/v1/auth/register", Map.of("email", "alice@example.com", "password", "password123", "accountName", "alice"), null);
        check(r.status == 201, "register alice -> 201", r);
        check(!r.raw.contains("passwordHash") && !r.raw.contains("salt"), "register response hides hash/salt", r);
        for (String n : List.of("bob", "carol", "dave", "erin")) {
            check(post("/v1/auth/register", Map.of("email", n + "@example.com", "password", "password123", "accountName", n), null).status == 201, "register " + n, null);
        }
        check(post("/v1/auth/register", Map.of("email", "alice@example.com", "password", "password123", "accountName", "alice2"), null).status == 409, "duplicate email -> 409", null);
        check(post("/v1/auth/register", Map.of("email", "x@example.com", "password", "short", "accountName", "xx_user"), null).status == 400, "short password -> 400", null);

        app.mq.drain();
        Res outbox = get("/v1/dev/outbox", null);
        List<?> emails = (List<?>) outbox.body.get("emails");
        check(emails.size() == 5, "5 verification emails in outbox", outbox);
        String link = emails.stream().map(e -> (Map<?, ?>) e).filter(e -> "alice@example.com".equals(e.get("to")))
                .map(e -> (String) e.get("link")).findFirst().orElseThrow();
        String token = link.substring(link.indexOf("token=") + 6);
        check(get("/v1/auth/verify-email?token=" + token, null).status == 200, "verify email link -> 200", null);
        check(get("/v1/auth/verify-email?token=" + token, null).status == 400, "verification token is single use", null);

        // DLQ: emails to @bounce.test always fail
        post("/v1/auth/register", Map.of("email", "zed@bounce.test", "password", "password123", "accountName", "zed"), null);
        app.mq.drain();
        Map<?, ?> queue = (Map<?, ?>) get("/v1/metrics", null).body.get("queue");
        check(((Number) queue.get("dlqSize")).intValue() == 1 && ((Number) queue.get("retried")).intValue() == 2,
                "failing email consumer retried twice then dead-lettered", null);

        // ---------- login / tokens ----------
        check(post("/v1/auth/login", Map.of("email", "alice@example.com", "password", "wrong-pass"), null).status == 401, "wrong password -> 401", null);
        Map<String, Object> alice = login("alice");
        String aliceTok = (String) alice.get("accessToken");
        String bobTok = (String) login("bob").get("accessToken");
        String carolTok = (String) login("carol").get("accessToken");
        String daveTok = (String) login("dave").get("accessToken");
        String erinTok = (String) login("erin").get("accessToken");
        String aliceId = (String) ((Map<?, ?>) alice.get("user")).get("id");
        check(Boolean.TRUE.equals(((Map<?, ?>) alice.get("user")).get("verified")), "alice is verified after clicking link", null);

        check(get("/v1/me", null).status == 401, "no token -> 401", null);
        check(get("/v1/me", aliceTok.substring(0, aliceTok.length() - 2) + "xx").status == 401, "tampered JWT -> 401", null);

        Res ref = post("/v1/auth/refresh", Map.of("refreshToken", alice.get("refreshToken")), null);
        check(ref.status == 200 && ref.body.get("accessToken") != null, "refresh token -> new access token", ref);
        check(post("/v1/auth/refresh", Map.of("refreshToken", alice.get("refreshToken")), null).status == 401, "refresh token rotation: reuse -> 401", null);

        // ---------- upload validation ----------
        Map<String, Object> img = Map.of("name", "a.png", "type", "image/png", "data", "data:image/png;base64," + PNG);
        check(post("/v1/posts", Map.of("caption", "x", "images", List.of(img)), null).status == 401, "upload without token -> 401", null);
        List<Object> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) six.add(img);
        check(post("/v1/posts", Map.of("images", six), aliceTok).status == 400, "6 images -> 400", null);
        check(post("/v1/posts", Map.of("images", List.of(Map.of("name", "v.mp4", "type", "video/mp4", "data", PNG))), aliceTok).status == 415, "video -> 415", null);
        String notImage = Base64.getEncoder().encodeToString("hello, I am a text file".getBytes());
        check(post("/v1/posts", Map.of("images", List.of(Map.of("name", "a.png", "type", "image/png", "data", notImage))), aliceTok).status == 415, "non-image bytes labelled image/png -> 415", null);
        byte[] big = new byte[10 * 1024 * 1024 + 10];
        big[0] = (byte) 0xff; big[1] = (byte) 0xd8; big[2] = (byte) 0xff;
        Res tooBig = post("/v1/posts", Map.of("images", List.of(Map.of("name", "big.jpg", "type", "image/jpeg", "data", Base64.getEncoder().encodeToString(big)))), aliceTok);
        check(tooBig.status == 413, "image over 10MB -> 413", tooBig);
        check(post("/v1/posts", Map.of("category", "cars", "images", List.of(img)), aliceTok).status == 400, "unknown category -> 400", null);

        // ---------- follow + fan-out on write ----------
        check(post("/v1/users/alice/follow", Map.of(), bobTok).status == 200, "bob follows alice (by account name)", null);
        check(post("/v1/users/" + aliceId + "/follow", Map.of(), aliceTok).status == 400, "can't follow yourself", null);

        Res up = post("/v1/posts", Map.of("caption", "Best ramen in town", "category", "food", "images", List.of(img, img, img, img)), aliceTok);
        check(up.status == 201, "alice uploads 4 photos -> 201", up);
        String postId = (String) up.body.get("id");
        check(((String) up.body.get("shareUrl")).endsWith("/p/" + postId), "upload returns share url", up);
        app.mq.drain();

        Res tl = get("/v1/timeline", bobTok);
        check(firstPostId(tl).equals(postId), "post fanned out to bob's timeline", tl);
        check(app.db.timelines.get(bobId()).stream().anyMatch(e -> e.postId().equals(postId)), "bob's precomputed (Redis) timeline holds the post", null);
        check(firstPostId(get("/v1/timeline", aliceTok)).equals(postId), "author sees own post", null);
        check(((List<?>) get("/v1/timeline", carolTok).body.get("items")).isEmpty(), "carol (not following) sees nothing", null);

        // image served from "S3"
        String url = (String) ((Map<?, ?>) ((List<?>) up.body.get("images")).get(0)).get("url");
        Res s3 = get(url, null);
        check(s3.status == 200 && "image/png".equals(s3.http.headers().firstValue("Content-Type").orElse("")), "image served from in-memory S3 with sniffed type", null);

        // share page is public
        Res share = get("/p/" + postId, null);
        check(share.status == 200 && share.raw.contains("Best ramen in town") && share.raw.contains("<img"), "public share page renders", null);
        check(get("/v1/posts/" + postId, null).status == 200, "GET post (CRUD) is public", null);

        // profile
        Res prof = get("/v1/profile?account_id=alice", bobTok);
        check(prof.status == 200 && !prof.raw.contains("alice@example.com") && Boolean.TRUE.equals(prof.body.get("isFollowing")),
                "profile by account name hides email from others, shows isFollowing", prof);
        check(get("/v1/profile?account_id=alice", aliceTok).raw.contains("alice@example.com"), "own profile shows email", null);

        // follow -> backfill: carol follows alice and gets her existing posts
        post("/v1/users/alice/follow", Map.of(), carolTok);
        app.mq.drain();
        check(firstPostId(get("/v1/timeline", carolTok)).equals(postId), "following backfills recent posts", null);

        // ---------- popular account: fan-out on read ----------
        post("/v1/users/alice/follow", Map.of(), daveTok); // alice now has 3 followers = threshold
        app.mq.drain();
        check(Boolean.TRUE.equals(get("/v1/profile?account_id=alice", null).body.get("popular")), "alice is now popular (>= 3 followers)", null);
        Res up2 = post("/v1/posts", Map.of("caption", "Sunset", "category", "travel", "images", List.of(img)), aliceTok);
        String post2 = (String) up2.body.get("id");
        app.mq.drain();
        check(app.db.timelines.get(bobId()).stream().noneMatch(e -> e.postId().equals(post2)), "popular post NOT pushed to bob's Redis timeline", null);
        check(firstPostId(get("/v1/timeline", bobTok)).equals(post2), "...but bob still sees it (merged on read)", null);
        Map<?, ?> tstats = (Map<?, ?>) get("/v1/metrics", null).body.get("timeline");
        check(((Number) tstats.get("skippedPopularPosts")).intValue() == 1, "metrics count the skipped fan-out", null);

        // ---------- suggestions: friends of friends ----------
        post("/v1/users/erin/follow", Map.of(), aliceTok); // bob -> alice -> erin
        Res sug = get("/v1/suggestions", bobTok);
        Map<?, ?> top = (Map<?, ?>) ((List<?>) sug.body.get("users")).get(0);
        check("erin".equals(top.get("accountName")) && ((Number) top.get("mutual")).intValue() == 1, "suggests erin to bob (friend of friend)", sug);

        // ---------- unfollow prunes timeline ----------
        post("/v1/posts", Map.of("caption", "erin's cat", "category", "pets", "images", List.of(img)), erinTok);
        app.mq.drain();
        check(get("/v1/timeline", aliceTok).raw.contains("erin's cat"), "alice sees erin's post", null);
        check(delete("/v1/users/erin/follow", aliceTok).status == 200, "alice unfollows erin", null);
        app.mq.drain();
        check(!get("/v1/timeline", aliceTok).raw.contains("erin's cat"), "unfollow prunes erin's posts from alice's timeline", null);

        // ---------- delete ----------
        check(delete("/v1/posts/" + postId, bobTok).status == 403, "bob can't delete alice's post", null);
        check(delete("/v1/posts/" + postId, aliceTok).status == 204, "alice deletes her post", null);
        check(get(url, null).status == 404, "deleted post's images removed from S3", null);
        check(!get("/v1/timeline", bobTok).raw.contains(postId), "deleted post disappears from timelines", null);

        // ---------- pagination ----------
        for (int i = 0; i < 4; i++) post("/v1/posts", Map.of("caption", "p" + i, "images", List.of(img)), daveTok);
        app.mq.drain();
        Res page1 = get("/v1/timeline?limit=2", daveTok);
        Object cursor = page1.body.get("nextBefore");
        Res page2 = get("/v1/timeline?limit=2&before=" + cursor, daveTok);
        check(((List<?>) page1.body.get("items")).size() == 2 && ((List<?>) page2.body.get("items")).size() == 2
                && !page1.raw.equals(page2.raw), "timeline paginates with before cursor", page2);

        // ---------- load balancer round robin ----------
        Set<String> instances = new HashSet<>();
        for (int i = 0; i < 6; i++) instances.add(get("/health", null).http.headers().firstValue("X-Gateway-Instance").orElse(""));
        check(instances.equals(Set.of("gw-1", "gw-2", "gw-3")), "load balancer spreads requests over 3 gateway instances", null);

        Res activity = get("/v1/activity", null);
        check(activity.raw.contains("\"upload\"") && activity.raw.contains("\"follow\""), "user activity log records actions", null);
        check(get("/nope", null).status == 404 && delete("/v1/timeline", aliceTok).status == 405, "404 / 405 handling", null);
    }

    static void rateLimiterTest() throws Exception {
        app.stop();
        Config c = new Config();
        c.port = 0;
        c.rateLimitCapacity = 5;
        c.rateLimitRefillPerSec = 0.001;
        app = new App(c, Path.of("public"));
        app.start();
        base = "http://localhost:" + app.port();
        int last = 0;
        for (int i = 0; i < 6; i++) last = get("/health", null).status;
        check(last == 429, "rate limiter returns 429 after the bucket is empty", null);
    }

    // ------------------------------------------------------------ helpers
    static String bobId() {
        return app.db.usersByAccountName.get("bob");
    }

    static String firstPostId(Res timeline) {
        List<?> items = (List<?>) timeline.body.get("items");
        return items.isEmpty() ? "" : (String) ((Map<?, ?>) items.get(0)).get("id");
    }

    static Map<String, Object> login(String name) throws Exception {
        Res r = post("/v1/auth/login", Map.of("email", name + "@example.com", "password", "password123"), null);
        check(r.status == 200, "login " + name, r);
        return r.body;
    }

    static Res get(String path, String token) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET(), token);
    }

    static Res delete(String path, String token) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).DELETE(), token);
    }

    static Res post(String path, Object body, String token) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body))), token);
    }

    @SuppressWarnings("unchecked")
    static Res send(HttpRequest.Builder b, String token) throws Exception {
        if (token != null) b.header("Authorization", "Bearer " + token);
        HttpResponse<byte[]> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        String raw = new String(res.body());
        Map<String, Object> body = Map.of();
        if (res.headers().firstValue("Content-Type").orElse("").startsWith("application/json") && !raw.isEmpty()) {
            Object parsed = Json.parse(raw);
            if (parsed instanceof Map) body = (Map<String, Object>) parsed;
        }
        return new Res(res.statusCode(), body, raw, res);
    }

    static void check(boolean ok, String name, Res r) {
        if (!ok) {
            System.out.println("FAIL  " + name + (r == null ? "" : "\n      status=" + r.status + " body=" + r.raw.substring(0, Math.min(400, r.raw.length()))));
            app.stop();
            System.exit(1);
        }
        passed++;
        System.out.println("ok    " + name);
    }
}
