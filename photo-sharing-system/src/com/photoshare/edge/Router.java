package com.photoshare.edge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tiny path router: "/v1/posts/{id}" matches "/v1/posts/abc" with id=abc; a trailing "*" captures the rest. */
public final class Router {
    public enum Auth { NONE, OPTIONAL, REQUIRED }

    @FunctionalInterface
    public interface Handler {
        Response handle(Request req) throws Exception;
    }

    public record Route(String method, String pattern, Auth auth, Handler handler) {}

    public record Match(Route route, Map<String, String> params, boolean pathMatched) {}

    private final List<Route> routes = new ArrayList<>();

    public void add(String method, String pattern, Auth auth, Handler handler) {
        routes.add(new Route(method, pattern, auth, handler));
    }

    public Match find(String method, String path) {
        boolean pathMatched = false;
        for (Route r : routes) {
            Map<String, String> params = match(r.pattern(), path);
            if (params == null) continue;
            pathMatched = true;
            if (r.method().equals(method) || (method.equals("HEAD") && r.method().equals("GET"))) return new Match(r, params, true);
        }
        return new Match(null, Map.of(), pathMatched);
    }

    private static Map<String, String> match(String pattern, String path) {
        String[] p = pattern.split("/", -1);
        String[] s = path.split("/", -1);
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < p.length; i++) {
            if (p[i].equals("*")) {
                params.put("rest", String.join("/", java.util.Arrays.copyOfRange(s, Math.min(i, s.length), s.length)));
                return params;
            }
            if (i >= s.length) return null;
            if (p[i].startsWith("{") && p[i].endsWith("}")) {
                if (s[i].isEmpty()) return null;
                params.put(p[i].substring(1, p[i].length() - 1), s[i]);
            } else if (!p[i].equals(s[i])) return null;
        }
        return p.length == s.length ? params : null;
    }
}
