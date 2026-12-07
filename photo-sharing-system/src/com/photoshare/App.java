package com.photoshare;

import com.photoshare.core.Config;
import com.photoshare.core.MessageQueue;
import com.photoshare.edge.ApiGateway;
import com.photoshare.edge.LoadBalancer;
import com.photoshare.edge.RateLimiter;
import com.photoshare.edge.Router;
import com.photoshare.service.AuthService;
import com.photoshare.service.EmailService;
import com.photoshare.service.FollowersService;
import com.photoshare.service.Monitor;
import com.photoshare.service.TimelineService;
import com.photoshare.service.UploadService;
import com.photoshare.store.InMemoryStores;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** Wires every box of the diagram together and starts the HTTP server. */
public final class App {
    public final Config config;
    public final InMemoryStores db = new InMemoryStores();
    public final MessageQueue mq;
    public final HttpServer server;

    public App(Config config, Path publicDir) throws IOException {
        this.config = config;
        this.mq = new MessageQueue(config.queueMaxAttempts, config.queueRetryDelayMs);

        Monitor monitor = new Monitor();
        AuthService auth = new AuthService(db, mq, config, monitor);
        EmailService email = new EmailService(db, mq, config);
        UploadService uploads = new UploadService(db, mq, config, monitor);
        FollowersService followers = new FollowersService(db, mq, config, monitor);
        TimelineService timeline = new TimelineService(db, mq, config, followers, uploads, auth, monitor);

        AtomicReference<LoadBalancer> lbRef = new AtomicReference<>();
        Router router = ApiGateway.routes(config, auth, email, uploads, followers, timeline, monitor, mq,
                () -> lbRef.get().stats(), publicDir);

        List<ApiGateway> gateways = new ArrayList<>();
        for (int i = 1; i <= config.gatewayInstances; i++) gateways.add(new ApiGateway("gw-" + i, router, auth, monitor));
        LoadBalancer lb = new LoadBalancer(gateways, new RateLimiter(config.rateLimitCapacity, config.rateLimitRefillPerSec));
        lbRef.set(lb);

        server = HttpServer.create(new InetSocketAddress(config.port), 0);
        server.createContext("/", lb);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    public void start() { server.start(); }

    public void stop() { server.stop(0); }

    public int port() { return server.getAddress().getPort(); }

    public static void main(String[] args) throws IOException {
        Config config = new Config();
        Path publicDir = Path.of(System.getProperty("photoshare.public", "public"));
        App app = new App(config, publicDir);
        app.start();
        System.out.println("Photo sharing system running on http://localhost:" + app.port());
        System.out.println("All data is in memory and disappears when you stop the process.");
    }
}
