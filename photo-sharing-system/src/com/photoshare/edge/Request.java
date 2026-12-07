package com.photoshare.edge;

import com.photoshare.core.HttpError;
import com.photoshare.core.Json;
import com.photoshare.service.AuthService.Principal;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Convenience wrapper around HttpExchange handed to route handlers. */
public final class Request {
    public final HttpExchange exchange;
    public final Map<String, String> params;
    public final Map<String, String> query;
    public Principal principal; // set by the gateway when a valid token is present

    Request(HttpExchange exchange, Map<String, String> params) {
        this.exchange = exchange;
        this.params = params;
        this.query = parseQuery(exchange.getRequestURI().getRawQuery());
    }

    public String header(String name) {
        return exchange.getRequestHeaders().getFirst(name);
    }

    public String userId() {
        return principal.userId();
    }

    /** Reads and parses a JSON body, refusing anything larger than maxBytes. */
    public Map<String, Object> json(long maxBytes) {
        String len = header("Content-Length");
        if (len != null && Long.parseLong(len) > maxBytes) throw new HttpError(413, "Request body too large");
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > maxBytes) throw new HttpError(413, "Request body too large");
                out.write(buf, 0, n);
            }
            return Json.parseObject(out.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new HttpError(400, "Could not read request body");
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, "Invalid JSON: " + e.getMessage());
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }
}
