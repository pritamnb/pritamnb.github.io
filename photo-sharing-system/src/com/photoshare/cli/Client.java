package com.photoshare.cli;

import com.photoshare.App;
import com.photoshare.core.Config;
import com.photoshare.core.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Interactive console client for the photo sharing API.
 *
 * <pre>
 *   java -cp out com.photoshare.cli.Client                 # talk to http://localhost:8080
 *   java -cp out com.photoshare.cli.Client http://host:p   # talk to another server
 *   java -cp out com.photoshare.cli.Client --embedded      # start a server in this JVM too
 * </pre>
 */
public final class Client {
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final String base;
    private String accessToken;
    private String refreshToken;
    private String me;          // account name of the logged-in user
    private Object timelineCursor;

    private record Res(int status, Object body) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map() { return body instanceof Map ? (Map<String, Object>) body : Map.of(); }
    }

    private static final class CliError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        CliError(String m) { super(m); }
    }

    public Client(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public static void main(String[] args) throws Exception {
        String base = "http://localhost:8080";
        App embedded = null;
        for (String a : args) {
            if (a.equals("--embedded")) {
                Config c = new Config();
                c.port = 0;
                embedded = new App(c);
                embedded.start();
                base = "http://localhost:" + embedded.port();
                c.publicBaseUrl = base;
                System.out.println("Started an embedded server on " + base);
            } else {
                base = a;
            }
        }
        new Client(base).repl();
        if (embedded != null) embedded.stop();
    }

    // ------------------------------------------------------------------ REPL

    void repl() throws IOException {
        System.out.println("Photo Share console client -> " + base + "   (type 'help')");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (true) {
            System.out.print((me == null ? "guest" : "@" + me) + "> ");
            System.out.flush();
            String line = in.readLine();
            if (line == null) break;
            List<String> argv = tokenize(line.trim());
            if (argv.isEmpty()) continue;
            String cmd = argv.remove(0).toLowerCase();
            if (cmd.equals("quit") || cmd.equals("exit")) break;
            try {
                run(cmd, argv);
            } catch (CliError e) {
                System.out.println("  ! " + e.getMessage());
            } catch (IOException e) {
                System.out.println("  ! Could not reach " + base + " (" + e.getClass().getSimpleName() + "). Is the server running?");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        System.out.println("bye");
    }

    private void run(String cmd, List<String> a) throws IOException, InterruptedException {
        switch (cmd) {
            case "help" -> help();
            case "register" -> {
                need(a, 3, "register <accountName> <email> <password>");
                call("POST", "/v1/auth/register", Map.of("accountName", a.get(0), "email", a.get(1), "password", a.get(2)));
                System.out.println("  registered @" + a.get(0) + ". Verification email is in the outbox (command: outbox)");
            }
            case "login" -> {
                need(a, 2, "login <email> <password>");
                saveTokens(call("POST", "/v1/auth/login", Map.of("email", a.get(0), "password", a.get(1))).map());
                System.out.println("  logged in as @" + me);
            }
            case "logout" -> {
                if (refreshToken != null) call("POST", "/v1/auth/logout", Map.of("refreshToken", refreshToken));
                accessToken = refreshToken = me = null;
                System.out.println("  logged out");
            }
            case "outbox" -> {
                for (Object o : list(call("GET", "/v1/dev/outbox", null).map().get("emails"))) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    System.out.printf("  %s  to %-24s %s%n", time(m.get("sentAt")), m.get("to"), m.get("link"));
                }
            }
            case "verify" -> {
                need(a, 1, "verify <token or full link from the outbox>");
                String t = a.get(0).contains("token=") ? a.get(0).substring(a.get(0).indexOf("token=") + 6) : a.get(0);
                call("GET", "/v1/auth/verify-email?token=" + enc(t), null);
                System.out.println("  email verified");
            }
            case "me" -> printProfile(authed("GET", "/v1/me", null).map());
            case "upload" -> upload(a);
            case "timeline", "more" -> {
                if (cmd.equals("timeline")) timelineCursor = null;
                else if (timelineCursor == null) throw new CliError("no more posts");
                String q = "?limit=" + (cmd.equals("timeline") && !a.isEmpty() ? a.get(0) : "10")
                        + (timelineCursor == null ? "" : "&before=" + timelineCursor);
                Map<String, Object> page = authed("GET", "/v1/timeline" + q, null).map();
                List<Object> items = list(page.get("items"));
                if (items.isEmpty()) System.out.println("  (nothing yet: upload something or follow people)");
                for (Object p : items) printPost((Map<?, ?>) p);
                timelineCursor = page.get("nextBefore");
                if (timelineCursor != null) System.out.println("  ... type 'more' for older posts");
            }
            case "profile" -> printProfile(authedOptional("/v1/profile?account_id=" + enc(a.isEmpty() ? requireMe() : a.get(0))).map());
            case "post", "share" -> {
                need(a, 1, cmd + " <postId>");
                Map<String, Object> p = call("GET", "/p/" + enc(a.get(0)), null).map();
                printPost(p);
                System.out.println("  share url: " + p.get("shareUrl"));
            }
            case "delete" -> {
                need(a, 1, "delete <postId>");
                authed("DELETE", "/v1/posts/" + enc(a.get(0)), null);
                System.out.println("  deleted");
            }
            case "download" -> {
                need(a, 2, "download <postId> <directory>");
                Map<String, Object> p = call("GET", "/v1/posts/" + enc(a.get(0)), null).map();
                Path dir = Files.createDirectories(Path.of(a.get(1)));
                int i = 0;
                for (Object o : list(p.get("images"))) {
                    Map<?, ?> img = (Map<?, ?>) o;
                    String key = (String) img.get("key");
                    Path out = dir.resolve(a.get(0) + "-" + (i++) + key.substring(key.lastIndexOf('.')));
                    HttpResponse<Path> r = http.send(HttpRequest.newBuilder(URI.create(base + img.get("url"))).build(), HttpResponse.BodyHandlers.ofFile(out));
                    System.out.println("  " + r.statusCode() + " -> " + out);
                }
            }
            case "follow", "unfollow" -> {
                need(a, 1, cmd + " <accountName>");
                authed(cmd.equals("follow") ? "POST" : "DELETE", "/v1/users/" + enc(a.get(0)) + "/follow", null);
                System.out.println("  " + (cmd.equals("follow") ? "now following @" : "unfollowed @") + a.get(0));
            }
            case "followers", "following" -> {
                String who = a.isEmpty() ? requireMe() : a.get(0);
                printUsers(list(call("GET", "/v1/users/" + enc(who) + "/" + cmd, null).map().get("users")));
            }
            case "suggest" -> printUsers(list(authed("GET", "/v1/suggestions", null).map().get("users")));
            case "metrics" -> System.out.println(pretty(call("GET", "/v1/metrics", null).body(), "  "));
            case "activity" -> {
                for (Object o : list(call("GET", "/v1/activity?limit=" + (a.isEmpty() ? "20" : a.get(0)), null).map().get("items"))) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    System.out.printf("  %s  %-14s %s %s%n", time(m.get("at")), m.get("action"), m.get("userId"),
                            m.get("details") == null ? "" : Json.stringify(m.get("details")));
                }
            }
            case "raw" -> { // raw GET for exploring the API
                need(a, 1, "raw <path>");
                Res r = accessToken == null ? call("GET", a.get(0), null) : authed("GET", a.get(0), null);
                System.out.println(pretty(r.body(), "  "));
            }
            default -> throw new CliError("unknown command '" + cmd + "' (type 'help')");
        }
    }

    private void help() {
        System.out.println("""
                  Account
                    register <accountName> <email> <password>
                    login <email> <password>            logout
                    outbox                               show "sent" verification emails
                    verify <token|link>                  verify your email
                    me                                   your profile
                  Photos
                    upload <category> <file> [file ...] [-c "caption"]
                         categories: food travel nature people pets art other (1-5 images, max 10MB each)
                    timeline [limit]    more             your feed, newest first
                    post <postId>       share <postId>   view a post / get its share url
                    download <postId> <dir>              save a post's images
                    delete <postId>
                  People
                    profile [accountName]
                    follow <accountName>   unfollow <accountName>
                    followers [accountName]   following [accountName]
                    suggest                              people you may know
                  Monitoring
                    metrics   activity [n]   raw <path>
                  quit""");
    }

    // ------------------------------------------------------------------ commands

    private void upload(List<String> a) throws IOException, InterruptedException {
        String caption = "";
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).equals("-c") && i + 1 < a.size()) caption = a.get(++i);
            else rest.add(a.get(i));
        }
        if (rest.size() < 2) throw new CliError("usage: upload <category> <file> [file ...] [-c \"caption\"]");
        List<Object> images = new ArrayList<>();
        for (String f : rest.subList(1, rest.size())) {
            Path p = Path.of(f);
            if (!Files.isRegularFile(p)) throw new CliError("no such file: " + f);
            String type = Files.probeContentType(p);
            images.add(Map.of("name", p.getFileName().toString(), "type", type == null ? "" : type,
                    "data", Base64.getEncoder().encodeToString(Files.readAllBytes(p))));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("category", rest.get(0));
        body.put("caption", caption);
        body.put("images", images);
        Map<String, Object> post = authed("POST", "/v1/posts", body).map();
        System.out.println("  uploaded " + images.size() + " image(s), post id " + post.get("id"));
        System.out.println("  share url: " + post.get("shareUrl"));
    }

    private void printPost(Map<?, ?> p) {
        System.out.printf("  [%s] @%s  (%s)  %s%n", p.get("id"), p.get("author"), p.get("category"), time(p.get("createdAt")));
        if (p.get("caption") != null && !p.get("caption").toString().isEmpty()) System.out.println("      \"" + p.get("caption") + "\"");
        for (Object o : list(p.get("images"))) {
            Map<?, ?> img = (Map<?, ?>) o;
            System.out.printf("      %s%s  (%s, %,d bytes)%n", base, img.get("url"), img.get("contentType"), ((Number) img.get("size")).longValue());
        }
    }

    private void printProfile(Map<String, Object> p) {
        System.out.printf("  @%s  %s%s%n", p.get("accountName"), p.containsKey("email") ? p.get("email") + "  " : "",
                Boolean.TRUE.equals(p.get("verified")) ? "[verified]" : "[email not verified]");
        System.out.printf("  %s followers | %s following%s%s%n", p.get("followers"), p.get("following"),
                Boolean.TRUE.equals(p.get("popular")) ? " | popular (fan-out on read)" : "",
                p.containsKey("isFollowing") ? (Boolean.TRUE.equals(p.get("isFollowing")) ? " | you follow them" : " | you don't follow them") : "");
        List<Object> posts = list(p.get("posts"));
        System.out.println("  " + posts.size() + " post(s)");
        for (Object o : posts) printPost((Map<?, ?>) o);
    }

    private void printUsers(List<Object> users) {
        if (users.isEmpty()) System.out.println("  (none)");
        for (Object o : users) {
            Map<?, ?> u = (Map<?, ?>) o;
            Object mutual = u.get("mutual");
            System.out.printf("  @%-20s %s followers%s%n", u.get("accountName"), u.get("followers"),
                    mutual instanceof Number n && n.intValue() > 0 ? " | " + n + " mutual" : "");
        }
    }

    // ------------------------------------------------------------------ HTTP

    private Res authed(String method, String path, Object body) throws IOException, InterruptedException {
        if (accessToken == null) throw new CliError("log in first");
        Res r = send(method, path, body, accessToken);
        if (r.status() == 401 && refreshToken != null) { // access token expired: refresh once and retry
            Res ref = send("POST", "/v1/auth/refresh", Map.of("refreshToken", refreshToken), null);
            if (ref.status() == 200) {
                saveTokens(ref.map());
                r = send(method, path, body, accessToken);
            }
        }
        return check(r);
    }

    private Res authedOptional(String path) throws IOException, InterruptedException {
        return accessToken == null ? call("GET", path, null) : authed("GET", path, null);
    }

    private Res call(String method, String path, Object body) throws IOException, InterruptedException {
        return check(send(method, path, body, null));
    }

    private Res send(String method, String path, Object body, String token) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(Json.stringify(body)));
        HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Object parsed = null;
        if (!res.body().isEmpty() && res.headers().firstValue("Content-Type").orElse("").startsWith("application/json")) parsed = Json.parse(res.body());
        return new Res(res.statusCode(), parsed);
    }

    private static Res check(Res r) {
        if (r.status() >= 400) throw new CliError("HTTP " + r.status() + ": " + r.map().getOrDefault("error", "request failed"));
        return r;
    }

    private void saveTokens(Map<String, Object> t) {
        accessToken = (String) t.get("accessToken");
        refreshToken = (String) t.get("refreshToken");
        me = (String) ((Map<?, ?>) t.get("user")).get("accountName");
    }

    // ------------------------------------------------------------------ utils

    private String requireMe() {
        if (me == null) throw new CliError("log in first, or give an account name");
        return me;
    }

    private static void need(List<String> a, int n, String usage) {
        if (a.size() < n) throw new CliError("usage: " + usage);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) {
        return o instanceof List ? (List<Object>) o : List.of();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String time(Object epochMs) {
        return epochMs instanceof Number n ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(n.longValue())) : "";
    }

    /** Splits a command line on spaces, keeping "quoted strings" together. */
    static List<String> tokenize(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false, has = false;
        for (char c : line.toCharArray()) {
            if (c == '"') { quoted = !quoted; has = true; }
            else if (Character.isWhitespace(c) && !quoted) {
                if (has) { out.add(cur.toString()); cur.setLength(0); has = false; }
            } else { cur.append(c); has = true; }
        }
        if (has) out.add(cur.toString());
        return out;
    }

    /** Indented JSON for the metrics / raw commands. */
    static String pretty(Object v, String indent) {
        if (v instanceof Map<?, ?> m) {
            if (m.isEmpty()) return "{}";
            StringBuilder sb = new StringBuilder("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sb.append(indent).append("  ").append(Json.stringify(String.valueOf(e.getKey()))).append(": ")
                        .append(pretty(e.getValue(), indent + "  ")).append(++i < m.size() ? ",\n" : "\n");
            }
            return sb.append(indent).append('}').toString();
        }
        if (v instanceof List<?> l) {
            if (l.isEmpty()) return "[]";
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < l.size(); i++) {
                sb.append(indent).append("  ").append(pretty(l.get(i), indent + "  ")).append(i + 1 < l.size() ? ",\n" : "\n");
            }
            return sb.append(indent).append(']').toString();
        }
        return Json.stringify(v);
    }
}
