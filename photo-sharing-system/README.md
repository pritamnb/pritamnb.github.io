# Photo Sharing System (in-memory, Java)

A runnable version of the photo-sharing system design diagram. Every box in the
diagram is a real Java class. Every database is a `ConcurrentHashMap`. It has
**no external dependencies and makes no network connections**: it uses only the
JDK (21+), and its HTTP server is `com.sun.net.httpserver`.

## Run

```bash
./run.sh            # http://localhost:8080  (PORT=9000 ./run.sh to change)
./test.sh           # 60 end-to-end checks against a real server on a random port
```

Open the page, register two accounts, follow one from the other (People tab),
upload 1–5 photos, and check the timeline. Stopping the process wipes all data.

## How the diagram maps to code

| Diagram box | Class | In-memory stand-in |
|---|---|---|
| User → Load Balancer | `edge/LoadBalancer` | round-robin over 3 gateway instances (`X-Gateway-Instance` header) |
| Rate Limiter | `edge/RateLimiter` | token bucket per client IP → `429` + `Retry-After` |
| API Gateway | `edge/ApiGateway`, `Router` | verifies JWT, routes, maps errors to HTTP |
| Register user / auth | `service/AuthService` | **SQL** → `users`, `usersByEmail`, `refreshTokens` maps |
| JWT, 12h expiry, 30d refresh | `core/Jwt` | HS256 via `javax.crypto.Mac`; refresh tokens rotate on every use |
| password (salt) | `AuthService.hash` | PBKDF2-HMAC-SHA256, random salt per user |
| Kafka / SQS, async, DLQ | `core/MessageQueue` | worker threads, 3 attempts with backoff, then dead-letter queue |
| Email verification (SNS/nodemailer) | `service/EmailService` | emails go to an outbox: `GET /v1/dev/outbox` |
| upload service (POST) | `service/UploadService` | bytes → **S3** map, `{userId, s3 urls}` → **MongoDB** map |
| Security: 10MB, no videos | `UploadService.validate` | size check + magic-byte sniffing (JPEG/PNG/GIF/WebP only) |
| CRUD service | `UploadService.getPost/deletePost` | |
| followers management (Neo4j) | `service/FollowersService` | adjacency sets; friends-of-friends suggestions |
| Fan-out write | `TimelineService` (`post.created` consumer) | pushes post ids into followers' **Redis** timelines |
| Fan-out read (popular / "trump") | `TimelineService.read` | accounts with ≥ `CELEBRITY_THRESHOLD` followers aren't pushed; their posts are merged in at read time |
| Timeline (Redis, timestamp) | `TimelineService.read` | newest first, `?limit=&before=` cursor |
| Profile | `GET /v1/profile?account_id=` | email visible only to the account owner |
| share with friends (share url) | `GET /p/{postId}` | public HTML page with the photos |
| Monitoring (AKHQ/Grafana/logs) | `service/Monitor` | `GET /v1/metrics`, `GET /v1/activity`, "Monitoring" tab |

## API

| Method | Path | Auth |
|---|---|---|
| POST | `/v1/auth/register` `{email, password, accountName}` | – |
| GET | `/v1/auth/verify-email?token=` | – |
| POST | `/v1/auth/login` `{email, password}` → `{accessToken, refreshToken}` | – |
| POST | `/v1/auth/refresh` `{refreshToken}` · `/v1/auth/logout` | – |
| GET | `/v1/me` | Bearer |
| GET | `/v1/profile?account_id=<id or accountName>` | optional |
| POST | `/v1/posts` `{caption, category, images:[{name, type, data(base64)}]}` | Bearer |
| GET / DELETE | `/v1/posts/{id}` | – / Bearer (owner) |
| GET | `/v1/timeline?limit=20&before=<ts>` | Bearer |
| POST / DELETE | `/v1/users/{idOrName}/follow` | Bearer |
| GET | `/v1/users/{idOrName}/followers` · `/following` | – |
| GET | `/v1/suggestions` | Bearer |
| GET | `/v1/metrics` · `/v1/activity` · `/v1/dev/outbox` · `/health` | – |
| GET | `/p/{postId}` (share page) · `/s3/{key}` (image bytes) | – |

Categories: `food, travel, nature, people, pets, art, other`.

## Things to try

- Register with an email ending in `@bounce.test`. The email consumer fails 3 times
  and the message lands in the DLQ (see the Monitoring tab).
- Have 3 accounts follow one user (the default `CELEBRITY_THRESHOLD=3`). That user's new posts
  skip fan-out on write (`skippedPopularPosts` in metrics), but followers still see them.
- `RATE_LIMIT_CAPACITY=5 ./run.sh`, then refresh quickly to get `429`s.

## Limitations (it's a demo)

- All data is lost on restart, and the JWT secret is regenerated on every start.
- The load balancer, gateways and queue all run in one JVM. They show the shape of the
  system, not real distribution.
- Monitoring and dev endpoints have no auth.
- Images are uploaded as base64 JSON, not multipart.
