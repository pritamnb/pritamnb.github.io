package com.photoshare.service;

import com.photoshare.core.Config;
import com.photoshare.core.HttpError;
import com.photoshare.core.Jwt;
import com.photoshare.core.MessageQueue;
import com.photoshare.store.InMemoryStores;
import com.photoshare.store.Models.RefreshToken;
import com.photoshare.store.Models.User;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * "Register user" + "auth" boxes from the diagram.
 * Users live in the "SQL" maps; passwords are salted PBKDF2 hashes.
 * Login returns a 12h access JWT plus a 30d refresh token that rotates on every use.
 */
public final class AuthService {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern ACCOUNT = Pattern.compile("^[a-zA-Z0-9_]{3,30}$");
    private static final SecureRandom RNG = new SecureRandom();
    private static final String DUMMY_SALT = "00000000000000000000000000000000";

    public record Principal(String userId, String accountName) {}

    private final InMemoryStores db;
    private final MessageQueue mq;
    private final Config config;
    private final Monitor monitor;

    public AuthService(InMemoryStores db, MessageQueue mq, Config config, Monitor monitor) {
        this.db = db;
        this.mq = mq;
        this.config = config;
        this.monitor = monitor;
    }

    public synchronized Map<String, Object> register(String email, String password, String accountName) {
        email = email == null ? "" : email.trim().toLowerCase();
        accountName = accountName == null ? "" : accountName.trim();
        password = password == null ? "" : password;
        if (!EMAIL.matcher(email).matches()) throw new HttpError(400, "A valid email is required");
        if (!ACCOUNT.matcher(accountName).matches()) throw new HttpError(400, "Account name must be 3-30 letters, digits or _");
        if (password.length() < 8) throw new HttpError(400, "Password must be at least 8 characters");
        if (db.usersByEmail.containsKey(email)) throw new HttpError(409, "Email already registered");
        if (db.usersByAccountName.containsKey(accountName.toLowerCase())) throw new HttpError(409, "Account name taken");

        String salt = HexFormat.of().formatHex(randomBytes(16));
        User user = new User(UUID.randomUUID().toString(), email, accountName, salt, hash(password, salt), System.currentTimeMillis());
        db.users.put(user.id, user);
        db.usersByEmail.put(email, user.id);
        db.usersByAccountName.put(accountName.toLowerCase(), user.id);

        String verifyToken = HexFormat.of().formatHex(randomBytes(24));
        db.emailVerifications.put(verifyToken, user.id);
        // Async step: the email service consumes this from the queue (Kafka/SQS in the diagram).
        mq.publish("user.registered", Map.of("userId", user.id, "email", email, "accountName", accountName, "verifyToken", verifyToken));
        monitor.activity(user.id, "register");
        return user.toPublic(true);
    }

    public Map<String, Object> login(String email, String password) {
        String id = email == null ? null : db.usersByEmail.get(email.trim().toLowerCase());
        User user = id == null ? null : db.users.get(id);
        // Hash even for unknown users so response time doesn't reveal which emails exist.
        String candidate = hash(password == null ? "" : password, user == null ? DUMMY_SALT : user.salt);
        if (user == null || !MessageDigest.isEqual(candidate.getBytes(), user.passwordHash.getBytes())) {
            throw new HttpError(401, "Invalid email or password");
        }
        monitor.activity(user.id, "login");
        return issueTokens(user);
    }

    public Map<String, Object> refresh(String refreshToken) {
        RefreshToken entry = refreshToken == null ? null : db.refreshTokens.remove(refreshToken); // single use
        if (entry == null || entry.expiresAt() < System.currentTimeMillis()) throw new HttpError(401, "Invalid or expired refresh token");
        User user = db.users.get(entry.userId());
        if (user == null) throw new HttpError(401, "User no longer exists");
        return issueTokens(user);
    }

    public void logout(String refreshToken) {
        if (refreshToken != null) db.refreshTokens.remove(refreshToken);
    }

    public Map<String, Object> verifyEmail(String token) {
        String userId = token == null ? null : db.emailVerifications.remove(token);
        if (userId == null) throw new HttpError(400, "Invalid or already used verification token");
        User user = db.users.get(userId);
        user.verified = true;
        monitor.activity(userId, "verify-email");
        return user.toPublic(true);
    }

    /** Used by the API gateway: "Authorization: Bearer &lt;jwt&gt;" -> principal, or null. */
    public Principal authenticate(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) return null;
        Map<String, Object> claims = Jwt.verify(authorizationHeader.substring(7), config.jwtSecret);
        if (claims == null || !"access".equals(claims.get("typ"))) return null;
        String userId = String.valueOf(claims.get("sub"));
        if (!db.users.containsKey(userId)) return null;
        return new Principal(userId, String.valueOf(claims.get("name")));
    }

    /** Look up by id or by account name. */
    public User findUser(String idOrAccountName) {
        if (idOrAccountName == null) return null;
        User u = db.users.get(idOrAccountName);
        if (u != null) return u;
        String id = db.usersByAccountName.get(idOrAccountName.toLowerCase());
        return id == null ? null : db.users.get(id);
    }

    private Map<String, Object> issueTokens(User user) {
        String access = Jwt.sign(Map.of("sub", user.id, "name", user.accountName, "typ", "access"), config.jwtSecret, config.accessTokenTtlSec);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        db.refreshTokens.put(refresh, new RefreshToken(user.id, System.currentTimeMillis() + config.refreshTokenTtlSec * 1000));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accessToken", access);
        m.put("refreshToken", refresh);
        m.put("tokenType", "Bearer");
        m.put("expiresIn", config.accessTokenTtlSec);
        m.put("user", user.toPublic(true));
        return m;
    }

    private static String hash(String password, String salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), HexFormat.of().parseHex(salt), 120_000, 256);
            return HexFormat.of().formatHex(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }
}
