package com.photoshare.edge;

import com.photoshare.core.Json;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** What a route handler returns; the gateway writes it out. */
public record Response(int status, String contentType, byte[] body, Map<String, String> headers) {
    public static Response json(int status, Object value) {
        return new Response(status, "application/json; charset=utf-8", Json.stringify(value).getBytes(StandardCharsets.UTF_8), new LinkedHashMap<>());
    }

    public static Response json(Object value) {
        return json(200, value);
    }

    public static Response html(int status, String html) {
        return new Response(status, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), new LinkedHashMap<>());
    }

    public static Response bytes(String contentType, byte[] body) {
        return new Response(200, contentType, body, new LinkedHashMap<>());
    }

    public static Response noContent() {
        return new Response(204, null, new byte[0], new LinkedHashMap<>());
    }

    public Response header(String name, String value) {
        headers.put(name, value);
        return this;
    }
}
