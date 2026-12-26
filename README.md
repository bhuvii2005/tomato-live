# Tomato Live — Order Dispatch & Live Tracking Backend

Production-oriented **Java 17 + Spring Boot 3.4** backend for high-throughput food delivery order dispatch, 5-second rider GPS ingestion, realtime SSE tracking with dynamic ETA, HMAC-signed payment webhooks, and grounded tool-calling AI support.

## Architecture Overview

- **Order & Tracking API (`Spring Boot 3.4`)**: Stateless JWT auth + RBAC (`customer`, `restaurant`, `rider`, `admin`), consistent JSON error envelope, Jakarta validation, and interactive OpenAPI docs at **`/docs`**.
- **System of Record (`PostgreSQL 16 + Flyway`)**: Orders, status audit history, dispatch offers, rider capacities, and idempotent payment events. Enforces zero double assignment and rider capacity limits via `SELECT ... FOR UPDATE`, partial unique indexes, and `CHECK` constraints.
- **Geospatial, Queue & Pub/Sub (`Redis 7`)**:
  - **Locations (`M3`)**: `GEOADD riders:geo` + `ZADD riders:heartbeat` + 60s `rider:online:<id>` TTL (zero Postgres writes per 5s ping).
  - **Async Dispatch (`M4`)**: Redis Streams (`dispatch:orders` consumer group) + atomic Lua-polled 30s timeout ZSET (`dispatch:offer_timeouts`) — dispatch never runs inside HTTP requests.
  - **Realtime Tracking (`M5`)**: Redis Pub/Sub (`order:track:<orderId>`) → Spring `SseEmitter` at `GET /api/orders/:id/track`.
  - **Rate Limiting (`Bonus`)**: Atomic Redis Lua fixed-window rate limiter (`X-RateLimit-*` + `429`).
- **Bonus Features Included**:
  1. **Route Batching**: Collinear 2-order batching on one route (`BatchingScorer` + `batch_group_id`).
  2. **Surge-Aware Assignment**: Live 5km zone `demand/supply` multiplier (`1.0x–2.5x`) + wider radius under surge (`GET /api/ops/surge`).
  3. **Distributed Rate Limiting**: Per-actor Redis Lua rate limiter.

---

## Quick Start (Local)

### Prerequisites
- Java 17+, Maven 3.9+, Docker Desktop (for Postgres 16 + Redis 7), Node 18+/22+ (for G2 simulator)

### 1. Start PostgreSQL & Redis
```bash
docker compose up -d
```

### 2. Run the Application
```bash
mvn spring-boot:run
```
- Health check: `GET http://localhost:8080/health`
- Interactive OpenAPI Swagger UI: **`http://localhost:8080/docs`**

### 3. Run Unit & Concurrency Integration Tests (G1)
```bash
mvn test
```

### 4. Run the Moving Rider & Order Stress Simulator (G2)
```bash
# 200 orders, 100 moving riders
node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 200 --duration 90

# Match the evaluator's 300 orders / 100 riders / 2 minutes stress test
node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 300 --duration 120
```

---

## Required API Contract & Test Hooks

| Method & Endpoint | Auth / Role | Description |
| :--- | :--- | :--- |
| `GET /docs` | Public | OpenAPI 3.1 Swagger UI |
| `GET /health` | Public | Postgres + Redis health check |
| `POST /api/auth/register` | Public | Register `customer`, `restaurant`, `rider`, `admin` |
| `POST /api/auth/login` | Public | Authenticate and receive JWT |
| `POST /api/orders` | `customer`, `admin` | Create order idempotently with `Idempotency-Key` header |
| `GET /api/orders/:id` | Owner / Assigned Rider / `admin` | Order JSON (`id`, `status`, `total`, live rider location & ETA) |
| `POST /api/orders/:id/status` | Role-gated | Strict state machine (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, plus cancellation rules) |
| `GET /api/orders/:id/track` | Owner / `admin` | **SSE** live tracking stream (`Authorization: Bearer` or `?token=`) |
| `POST /api/riders/:id/location` | `rider` (self), `admin` | 5s GPS ping → Redis GEO + 60s heartbeat + live ETA push |
| `GET /api/riders/:id/offers` | `rider` (self), `admin` | **Test Hook:** `{"offers": [{"offer_id", "order_id", ...}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | `rider` (self), `admin` | Atomic row-locked offer acceptance |
| `POST /api/payments/webhook` | Signed HMAC | **Test Hook:** `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` |
| `POST /api/support/ask` | `customer`, `admin` | Grounded AI support Q&A via live tool calls + ops delay classification |
| `POST /api/eval/actors` | Public (flag-gated) | **Test Hook:** Bulk-creates riders, restaurants, customers near `{lat, lng}` |
| `GET /api/ops/delays` & `GET /api/ops/surge` | `admin` | Ops views for delay classifications and live surge zones |

---

## Realtime Tracking Channel (`GET /api/orders/:id/track`)

Server-Sent Events (`Content-Type: text/event-stream`). Authenticate via `Authorization: Bearer <jwt>` header or `?token=<jwt>` query parameter.

### Event Types Emitted
- `snapshot` — sent immediately on connect with current `status`, `rider_location`, `eta_seconds`, `eta_at`, and `distance_remaining_km`.
- `status_update` — emitted whenever the order transitions state (`ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`).
- `rider_assigned` — emitted immediately when a rider accepts a dispatch offer.
- `location_update` — emitted on every 5-second rider GPS ping with updated `lat`, `lng`, `speed_kmh`, `eta_seconds`, `eta_at`, and `distance_remaining_km`.
- `: heartbeat <unix>` — SSE comment sent every 15s to prevent proxy idle timeouts.

The stream automatically closes cleanly after emitting a terminal (`DELIVERED` or `CANCELLED`) event.

---

## Environment Variables (Deployment)

| Variable | Default | Purpose |
| :--- | :--- | :--- |
| `PORT` | `8080` | HTTP server port |
| `APP_MODE` | `all` | `all` (API + Worker), `api`, or `worker` |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/tomato_live` | PostgreSQL JDBC URL |
| `DATABASE_USER` | `tomato` | PostgreSQL user |
| `DATABASE_PASSWORD` | `tomato_dev_password` | PostgreSQL password |
| `REDIS_HOST` | `localhost` | Redis host |
| `REDIS_PORT` | `6379` | Redis port |
| `REDIS_PASSWORD` | *(empty)* | Redis password (if required) |
| `JWT_SECRET` | *(dev secret)* | 256-bit secret for signing JWTs |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Secret for HMAC-SHA256 webhook verification |
| `ENABLE_EVAL_HOOKS` | `true` | Enables `POST /api/eval/actors` (`false` returns `404`) |
| `GEMINI_API_KEY` | *(optional)* | Enables live Gemini tool calling for `/api/support/ask` (falls back cleanly to grounded tools engine if unset) |
| `RATE_LIMIT_ENABLED` | `true` | Enables distributed Redis Lua rate limiting (`X-RateLimit-*` + `429`) |
| `RATE_LIMIT_DEFAULT_RPM` | `3000` | Per-actor requests/min ceiling for core API routes |
| `RATE_LIMIT_LOCATION_RPM` | `3000` | Per-actor requests/min ceiling for rider GPS pings |
| `RATE_LIMIT_SUPPORT_RPM` | `300` | Per-actor requests/min ceiling for `/api/support/*` |
| `RATE_LIMIT_AUTH_RPM` | `600` | Per-actor/IP requests/min ceiling for `/api/auth/*` |

### Cloud Deployment Checklist (Render / Railway / Fly.io / Docker)
```bash
docker build -t tomato-live:latest .
docker run -p 8080:8080 \
  -e DATABASE_URL="jdbc:postgresql://<pg-host>:5432/tomato_live" \
  -e DATABASE_USER="tomato" \
  -e DATABASE_PASSWORD="<password>" \
  -e REDIS_HOST="<redis-host>" \
  -e REDIS_PORT="6379" \
  -e ENABLE_EVAL_HOOKS="true" \
  -e PAYMENT_WEBHOOK_SECRET="whsec_aiopen_r2_test" \
  tomato-live:latest
```

---

## Design & Change Documentation
- `docs/DECISIONS.md` — Architectural Decision Records (why every choice was made)
- `docs/CHANGE_LOG.md` — Phase-by-phase log of every change & rationale
- `docs/WALKTHROUGH_PREP.md` — Walkthrough Q&A reference with exact file & SQL pointers
