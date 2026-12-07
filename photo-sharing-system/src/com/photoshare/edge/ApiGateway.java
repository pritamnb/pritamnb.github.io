package com.photoshare.edge;

import com.photoshare.core.Config;
import com.photoshare.core.HttpError;
import com.photoshare.core.MessageQueue;
import com.photoshare.edge.Router.Auth;
import com.photoshare.service.AuthService;
import com.photoshare.service.EmailService;
import com.photoshare.service.FollowersService;
import com.photoshare.service.Monitor;
import com.photoshare.service.TimelineService;
import com.photoshare.service.UploadService;
import com.photoshare.service.UploadService.IncomingImage;
import com.photoshare.store.Models.ImageRef;
import com.photoshare.store.Models.Post;
import com.photoshare.store.Models.S3Object;
import com.photoshare.store.Models.User;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * API gateway: authenticates the request (JWT), routes it to the right service,
 * and turns results / errors into HTTP responses. Instances are stateless, so the
 * load balancer can spread requests across several of them.
 */
public final class ApiGateway {
    public final String instanceId;
    private final Router router;
    private final AuthService auth;
    private final Monitor monitor;

    public ApiGateway(String instanceId, Router router, AuthService auth, Monitor monitor) {
        this.instanceId = instanceId;
        this.router = router;
        this.auth = auth;
        this.monitor = monitor;
    }

    public void handle(HttpExchange ex) throws IOException {
        long start = System.nanoTime();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        Router.Match match = router.find(method, path);
        String routeName = match.route() == null ? "unmatched" : method + " " + match.route().pattern();
        Response res;
        try {
            if (match.route() == null) {
                throw match.pathMatched() ? new HttpError(405, "Method not allowed") : new HttpError(404, "Not found");
            }
            Request req = new Request(ex, match.params());
            if (match.route().auth() != Auth.NONE) {
                req.principal = auth.authenticate(req.header("Authorization"));
                if (req.principal == null && match.route().auth() == Auth.REQUIRED) throw new HttpError(401, "Missing or invalid access token");
            }
            res = match.route().handler().handle(req);
        } catch (HttpError e) {
            res = Response.json(e.status, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            res = Response.json(500, Map.of("error", "Internal server error"));
        }
        res.header("X-Gateway-Instance", instanceId);
        write(ex, res);
        monitor.request(routeName, res.status(), (System.nanoTime() - start) / 1_000_000);
    }

    static void write(HttpExchange ex, Response res) throws IOException {
        res.headers().forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        if (res.contentType() != null) ex.getResponseHeaders().set("Content-Type", res.contentType());
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        boolean noBody = res.status() == 204 || ex.getRequestMethod().equals("HEAD");
        ex.sendResponseHeaders(res.status(), noBody ? -1 : res.body().length);
        if (!noBody) try (OutputStream os = ex.getResponseBody()) { os.write(res.body()); }
        ex.close();
    }

    // ------------------------------------------------------------------ routes

    /** Builds the shared route table used by every gateway instance. */
    public static Router routes(Config config, AuthService auth, EmailService email, UploadService uploads,
                                FollowersService followers, TimelineService timeline, Monitor monitor,
                                MessageQueue mq, LoadBalancer.StatsSource lbStats, Path publicDir) {
        Router r = new Router();
        long smallBody = 64 * 1024;
        // base64 inflates by 4/3; allow every image at max size plus some slack for JSON
        long uploadBody = config.maxImagesPerPost * config.maxImageBytes * 4 / 3 + 1024 * 1024;

        // ---- static UI + share page + "S3" object serving
        r.add("GET", "/", Auth.NONE, req -> Response.html(200, Files.readString(publicDir.resolve("index.html"))));
        r.add("GET", "/s3/*", Auth.NONE, req -> {
            S3Object obj = uploads.getObject(req.params.get("rest"));
            if (obj == null) throw new HttpError(404, "Object not found");
            return Response.bytes(obj.contentType(), obj.body()).header("Cache-Control", "public, max-age=31536000, immutable");
        });
        r.add("GET", "/p/{id}", Auth.NONE, req -> sharePage(uploads.getPost(req.params.get("id")), auth));

        // ---- auth
        r.add("POST", "/v1/auth/register", Auth.NONE, req -> {
            Map<String, Object> b = req.json(smallBody);
            return Response.json(201, Map.of("user", auth.register(str(b, "email"), str(b, "password"), str(b, "accountName")),
                    "message", "Registered. Check the dev outbox (GET /v1/dev/outbox) for the verification link."));
        });
        r.add("POST", "/v1/auth/login", Auth.NONE, req -> {
            Map<String, Object> b = req.json(smallBody);
            return Response.json(auth.login(str(b, "email"), str(b, "password")));
        });
        r.add("POST", "/v1/auth/refresh", Auth.NONE, req -> Response.json(auth.refresh(str(req.json(smallBody), "refreshToken"))));
        r.add("POST", "/v1/auth/logout", Auth.NONE, req -> {
            auth.logout(str(req.json(smallBody), "refreshToken"));
            return Response.noContent();
        });
        r.add("GET", "/v1/auth/verify-email", Auth.NONE, req -> {
            try {
                Map<String, Object> u = auth.verifyEmail(req.query.get("token"));
                return Response.html(200, page("Email verified", "<p>Thanks <b>" + esc((String) u.get("accountName"))
                        + "</b>, your email is verified.</p><p><a href=\"/\">Back to the app</a></p>"));
            } catch (HttpError e) {
                return Response.html(e.status, page("Verification failed", "<p>" + esc(e.getMessage()) + "</p><p><a href=\"/\">Back</a></p>"));
            }
        });
        r.add("GET", "/v1/me", Auth.REQUIRED, req -> Response.json(profile(auth.findUser(req.userId()), req.userId(), auth, uploads, followers, timeline)));

        // ---- profile: GET v1/profile?account_id=...
        r.add("GET", "/v1/profile", Auth.OPTIONAL, req -> {
            User u = auth.findUser(req.query.get("account_id"));
            if (u == null) throw new HttpError(404, "User not found");
            return Response.json(profile(u, req.principal == null ? null : req.userId(), auth, uploads, followers, timeline));
        });

        // ---- upload + CRUD
        r.add("POST", "/v1/posts", Auth.REQUIRED, req -> {
            Map<String, Object> b = req.json(uploadBody);
            List<IncomingImage> images = new ArrayList<>();
            if (b.get("images") instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) throw new HttpError(400, "Each image must be an object {name, type, data}");
                    images.add(new IncomingImage(s(m.get("name")), s(m.get("type")), s(m.get("data"))));
                }
            }
            Post post = uploads.createPost(req.userId(), str(b, "caption"), str(b, "category"), images);
            Map<String, Object> out = timeline.withAuthor(post);
            out.put("shareUrl", config.publicBaseUrl + "/p/" + post.id());
            return Response.json(201, out);
        });
        r.add("GET", "/v1/posts/{id}", Auth.NONE, req -> Response.json(timeline.withAuthor(uploads.getPost(req.params.get("id")))));
        r.add("DELETE", "/v1/posts/{id}", Auth.REQUIRED, req -> {
            uploads.deletePost(req.userId(), req.params.get("id"));
            return Response.noContent();
        });

        // ---- timeline
        r.add("GET", "/v1/timeline", Auth.REQUIRED, req -> Response.json(
                timeline.read(req.userId(), intParam(req, "limit", 20), longParam(req, "before", 0))));

        // ---- followers management
        r.add("POST", "/v1/users/{id}/follow", Auth.REQUIRED, req -> {
            followers.follow(req.userId(), resolveUserId(auth, req.params.get("id")));
            return Response.json(Map.of("following", true));
        });
        r.add("DELETE", "/v1/users/{id}/follow", Auth.REQUIRED, req -> {
            followers.unfollow(req.userId(), resolveUserId(auth, req.params.get("id")));
            return Response.json(Map.of("following", false));
        });
        r.add("GET", "/v1/users/{id}/followers", Auth.NONE, req -> Response.json(Map.of("users",
                summaries(followers.followersOf(resolveUserId(auth, req.params.get("id"))), auth, followers))));
        r.add("GET", "/v1/users/{id}/following", Auth.NONE, req -> Response.json(Map.of("users",
                summaries(followers.followingOf(resolveUserId(auth, req.params.get("id"))), auth, followers))));
        r.add("GET", "/v1/suggestions", Auth.REQUIRED, req -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (FollowersService.Suggestion s : followers.suggestions(req.userId(), intParam(req, "limit", 10))) {
                Map<String, Object> m = summary(auth.findUser(s.userId()), followers);
                m.put("mutual", s.mutual());
                out.add(m);
            }
            return Response.json(Map.of("users", out));
        });

        // ---- monitoring + dev helpers (no auth: this is a local demo)
        r.add("GET", "/v1/metrics", Auth.NONE, req -> {
            Map<String, Object> m = new LinkedHashMap<>(monitor.snapshot());
            m.put("loadBalancer", lbStats.stats());
            m.put("queue", mq.snapshot());
            m.put("timeline", timeline.stats());
            m.put("config", Map.of("note", "all stores are in-memory maps", "maxImageMB", config.maxImageBytes / 1048576,
                    "maxImagesPerPost", config.maxImagesPerPost, "celebrityThreshold", config.celebrityThreshold));
            return Response.json(m);
        });
        r.add("GET", "/v1/activity", Auth.NONE, req -> Response.json(Map.of("items", monitor.recentActivity(intParam(req, "limit", 50)))));
        r.add("GET", "/v1/dev/outbox", Auth.NONE, req -> Response.json(Map.of("emails", email.outbox())));
        r.add("GET", "/health", Auth.NONE, req -> Response.json(Map.of("status", "ok")));
        return r;
    }

    private static Map<String, Object> profile(User u, String viewerId, AuthService auth, UploadService uploads,
                                               FollowersService followers, TimelineService timeline) {
        boolean self = u.id.equals(viewerId);
        Map<String, Object> m = u.toPublic(self); // email only shown to the owner
        m.putAll(followers.counts(u.id));
        if (viewerId != null && !self) m.put("isFollowing", followers.isFollowing(viewerId, u.id));
        List<Map<String, Object>> posts = new ArrayList<>();
        for (Post p : uploads.postsByUser(u.id, 50)) posts.add(timeline.withAuthor(p));
        m.put("posts", posts);
        return m;
    }

    private static Map<String, Object> summary(User u, FollowersService followers) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id);
        m.put("accountName", u.accountName);
        m.putAll(followers.counts(u.id));
        return m;
    }

    private static List<Map<String, Object>> summaries(Iterable<String> ids, AuthService auth, FollowersService followers) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) {
            User u = auth.findUser(id);
            if (u != null) out.add(summary(u, followers));
        }
        return out;
    }

    private static String resolveUserId(AuthService auth, String idOrName) {
        User u = auth.findUser(idOrName);
        if (u == null) throw new HttpError(404, "User not found");
        return u.id;
    }

    private static Response sharePage(Post post, AuthService auth) {
        User author = auth.findUser(post.userId());
        StringBuilder imgs = new StringBuilder();
        for (ImageRef img : post.images()) imgs.append("<img src=\"").append(esc(img.url())).append("\" alt=\"\">");
        String title = (author == null ? "Someone" : author.accountName) + " shared " + post.images().size() + " photo(s)";
        String body = "<p class=\"meta\">" + esc(post.category()) + " · " + new java.util.Date(post.createdAt()) + "</p>"
                + "<p>" + esc(post.caption()) + "</p><div class=\"grid\">" + imgs + "</div><p><a href=\"/\">Open the app</a></p>";
        return Response.html(200, page(title, body));
    }

    private static String page(String title, String body) {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + esc(title) + "</title><meta property=\"og:title\" content=\"" + esc(title) + "\">"
                + "<style>body{font-family:system-ui,sans-serif;max-width:760px;margin:2rem auto;padding:0 1rem;color:#1f2328}"
                + ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:8px}"
                + ".grid img{width:100%;aspect-ratio:1;object-fit:cover;border-radius:8px}.meta{color:#666}</style></head>"
                + "<body><h1>" + esc(title) + "</h1>" + body + "</body></html>";
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String str(Map<String, Object> m, String k) {
        return s(m.get(k));
    }

    private static String s(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int intParam(Request req, String name, int def) {
        try {
            return req.query.containsKey(name) ? Integer.parseInt(req.query.get(name)) : def;
        } catch (NumberFormatException e) {
            throw new HttpError(400, name + " must be a number");
        }
    }

    private static long longParam(Request req, String name, long def) {
        try {
            return req.query.containsKey(name) ? Long.parseLong(req.query.get(name)) : def;
        } catch (NumberFormatException e) {
            throw new HttpError(400, name + " must be a number");
        }
    }

}
