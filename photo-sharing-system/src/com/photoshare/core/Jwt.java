package com.photoshare.core;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal HS256 JSON Web Token implementation using only the JDK. */
public final class Jwt {
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();
    private static final String HEADER = ENC.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private Jwt() {}

    public static String sign(Map<String, Object> claims, byte[] secret, long ttlSeconds) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> body = new LinkedHashMap<>(claims);
        body.put("iat", now);
        body.put("exp", now + ttlSeconds);
        String payload = ENC.encodeToString(Json.stringify(body).getBytes(StandardCharsets.UTF_8));
        return HEADER + "." + payload + "." + ENC.encodeToString(hmac(HEADER + "." + payload, secret));
    }

    /** Returns the claims, or null if the token is malformed, tampered with or expired. */
    public static Map<String, Object> verify(String token, byte[] secret) {
        if (token == null) return null;
        String[] parts = token.split("\\.");
        if (parts.length != 3) return null;
        try {
            byte[] expected = hmac(parts[0] + "." + parts[1], secret);
            if (!MessageDigest.isEqual(expected, DEC.decode(parts[2]))) return null; // constant-time
            Map<String, Object> claims = Json.parseObject(new String(DEC.decode(parts[1]), StandardCharsets.UTF_8));
            if (!(claims.get("exp") instanceof Number exp) || exp.longValue() < System.currentTimeMillis() / 1000) return null;
            return claims;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] hmac(String data, byte[] secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
