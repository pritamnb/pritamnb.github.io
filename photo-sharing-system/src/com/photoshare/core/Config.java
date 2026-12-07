package com.photoshare.core;

import java.security.SecureRandom;

/** All tunables in one place. Every value can be overridden with an environment variable. */
public final class Config {
    public int port = env("PORT", 8080);
    public String publicBaseUrl = System.getenv().getOrDefault("PUBLIC_BASE_URL", "http://localhost:" + port);

    public byte[] jwtSecret = randomSecret();
    public long accessTokenTtlSec = 12 * 3600;        // 12h (diagram: "expiration - 12h")
    public long refreshTokenTtlSec = 30L * 24 * 3600; // 30d (diagram: "refresh token (30d)")

    public long maxImageBytes = 10L * 1024 * 1024;    // 10MB (diagram: "Security - 10mb")
    public int maxImagesPerPost = 5;                  // diagram: "4-5 pictures"

    /** Accounts with at least this many followers are "popular": fan-out on read instead of write. */
    public int celebrityThreshold = env("CELEBRITY_THRESHOLD", 3);
    public int maxTimelineEntries = 500;

    public int gatewayInstances = 3;
    public double rateLimitCapacity = env("RATE_LIMIT_CAPACITY", 120);
    public double rateLimitRefillPerSec = 2;

    public int queueMaxAttempts = 3;
    public long queueRetryDelayMs = 20;

    private static int env(String name, int def) {
        String v = System.getenv(name);
        return v == null ? def : Integer.parseInt(v);
    }

    private static byte[] randomSecret() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b;
    }
}
