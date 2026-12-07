# Food photo feed: design

## Requirements (from our conversation)

| | |
|---|---|
| **Uploader** | Just me. Others uploading is "not the end of the world". |
| **Volume** | 4–5 photos a day (meals and snacks). |
| **Viewers** | 4–5 close friends, all local, opening one shared URL. |
| **View** | One page showing the latest photos, newest first. |
| **Content** | Photos only. No captions, location, likes or comments for now. |
| **Auth** | Not needed for viewing. |
| **The real constraint** | **Cheap to build and cheap to run.** |

Scale is tiny: roughly 1,800 photos a year and maybe a few hundred page views a month. Any design that holds up under load is overkill here, so the job is to pick the one with the fewest moving parts that cost money.

## Decision: no server at all

The conversation started from "monolith, not microservices". That's right, but we can go one step further: **don't run a server.** A monolith on EC2 or Lightsail still costs about $4–10 a month even when it's idle, which is most of the time, and it has to be patched. At this scale every server-side job can go to a managed service that charges per request, and at our request count that's basically zero.

```
                    ┌──────────────────────────────┐
  friends ─────────▶│ GitHub Pages (free)          │  index.html / upload.html
  me      ─────────▶│ pritamnb.github.io/photos/   │  static HTML + JS
                    └──────────────┬───────────────┘
                                   │
         ┌─────────────────────────┼───────────────────────────┐
         │ list + view (public)    │ upload (me)               │
         ▼                         ▼                           │
 ┌───────────────┐   1. POST x-upload-key   ┌──────────────────┴──┐
 │  S3 bucket    │◀──────────────────────── │ Lambda Function URL │
 │  photos/*.jpg │   (returns presigned     │ (signs upload form) │
 │               │    POST, valid 2 min)    └─────────────────────┘
 │               │◀── 2. browser POSTs the JPEG straight to S3
 └───────────────┘
```

### Components

1. **Frontend: GitHub Pages.** Two static pages already live in this repo. Hosting and HTTPS are free.
2. **Storage: S3** (your choice, and a good one). It's durable, costs fractions of a cent per GB, and serves images directly to browsers.
3. **The "database" is the S3 key.** Each photo is stored as `photos/<9999999999999 − upload_ms>-<random>.jpg`. S3 lists keys in alphabetical order, so the inverted timestamp puts the **newest photo first**. One public `ListObjectsV2` call then gives the feed, with pagination ("Load older") for free. The upload time is encoded in the key, so we don't need DynamoDB or RDS.
4. **Upload: one Lambda behind a Function URL.** It checks a shared upload key and returns a **presigned POST** that's valid for 2 minutes. The photo bytes go straight from the browser to S3 and never pass through Lambda. Function URLs are free, which saves us API Gateway.
5. **Shrinking in the browser.** Before upload, the page resizes each photo to a 1600 px long edge at JPEG quality 0.82. A 4 MB phone photo becomes about 250–400 KB, which cuts storage and transfer roughly 10× and makes the feed load fast. Redrawing through a canvas also **strips EXIF data**, so the GPS coordinates of your kitchen are never published.

### Why the upload key, if auth "doesn't matter"?

Viewing is fully public, as you asked. Uploading is the one place where a stranger could cost you money by filling the bucket, which breaks the one hard requirement. A shared secret typed once and remembered by the browser costs nothing and closes that gap. The presigned POST also enforces `Content-Type: image/jpeg` and a 5 MB size limit on the S3 side.

## Cost estimate (eu-west-2, London)

| Item | Usage per month | Cost |
|---|---|---|
| GitHub Pages | hosting + HTTPS | **$0** |
| S3 storage | +~45 MB per month (≈550 MB after a year) | ~$0.01 after year 1, growing ~1¢/yr |
| S3 PUT requests | ~150 uploads | ~$0.001 |
| S3 GET + LIST | ~10k (images are cached as `immutable`, so each friend downloads a photo once) | ~$0.005 |
| Data transfer out | ~1–2 GB | **$0** (first 100 GB/month is free) |
| Lambda + Function URL | ~150 invocations | **$0** (always-free tier: 1M/month) |
| CloudWatch logs | a few KB, 7-day retention | $0 |
| **Total** | | **well under $0.10/month** |

Build cost: one CloudFormation template, two HTML pages, no build step and no dependencies.

Optional extra: a custom domain is about £10/year, and you can point it at GitHub Pages.

## Alternatives considered

| Option | Why not (for now) |
|---|---|
| EC2 / Lightsail monolith | $4–10/month idle, plus patching and backups. Most expensive for no benefit at this scale. |
| API Gateway + DynamoDB for metadata | Works, but it's two more services. The inverted-timestamp key already gives ordering and paging. |
| CloudFront in front of S3 | Useful for global users or heavy traffic. Your 5 friends are local and the free egress tier covers you. Add it later if you want a private bucket (OAC) or a custom image domain. |
| Cognito unauthenticated identities | Lets the browser upload with temporary IAM credentials, but it's more setup and harder to reason about than one 30-line function. |
| Just use Google Photos shared album / Instagram close friends | Honestly the cheapest of all ($0, no build). Worth naming. The design above is for when you want your own site and URL. |

## Easy next steps (still ~free)

- **Captions:** pass a `caption` to the signer and store it as S3 object metadata (`x-amz-meta-caption`). Or encode a short slug in the key so the listing still needs no extra calls.
- **Delete:** delete from the S3 console, or add a `DELETE` path to the same Lambda behind the same upload key.
- **Thumbnails:** produce a second, 400 px image in the browser during upload and list `thumbs/`. That's only worth it if the feed ever feels slow.
- **"New photo" notifications:** S3 event → SNS email to friends. Also within the free tier.
