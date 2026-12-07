package com.photoshare.service;

import com.photoshare.core.Config;
import com.photoshare.core.MessageQueue;
import com.photoshare.store.InMemoryStores;
import com.photoshare.store.Models.Email;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Email verification consumer (SNS / nodemailer in the diagram).
 * No mail is really sent: messages land in an in-memory outbox (GET /v1/dev/outbox).
 * Addresses ending in "@bounce.test" always fail, so you can watch retries and the DLQ.
 */
public final class EmailService {
    private final InMemoryStores db;

    public EmailService(InMemoryStores db, MessageQueue mq, Config config) {
        this.db = db;
        mq.subscribe("user.registered", "email-verification", payload -> {
            String email = (String) payload.get("email");
            if (email.endsWith("@bounce.test")) throw new IllegalStateException("SMTP rejected " + email);
            String link = config.publicBaseUrl + "/v1/auth/verify-email?token=" + payload.get("verifyToken");
            db.outbox.addLast(new Email(email, "Verify your email",
                    "Hi " + payload.get("accountName") + ", confirm your address: " + link, link, System.currentTimeMillis()));
            while (db.outbox.size() > 200) db.outbox.pollFirst();
            System.out.println("[email] verification mail \"sent\" to " + email + " -> " + link);
        });
    }

    public List<Email> outbox() {
        List<Email> list = new ArrayList<>(db.outbox);
        Collections.reverse(list);
        return list;
    }
}
