# Tomato Live — Order Dispatch & Live Tracking Backend

Production-oriented **Java 17 + Spring Boot 3.4** backend for high-throughput food delivery order dispatch, 5-second rider GPS ingestion, realtime SSE tracking with dynamic ETA, HMAC-signed payment webhooks, and grounded tool-calling AI support.

> See [ARCHITECTURE.md](./ARCHITECTURE.md) for the full system diagram, PostgreSQL/Redis data model, deadlock-free concurrency proof, and engineering trade-offs.

---

## Feature Status

| Area | Requirement | Status | Verification |
| :--- | :--- | :--- | :--- |
| **M1** | Auth & RBAC (`customer`, `restaurant`, `rider`, `admin` JWT), validation, consistent error envelope, OpenAPI `/docs` | **Complete** | Unit + live integration tests (`400/401/403/404/405/409/415/429` verified) |
| **M2** | Order state machine (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` + cancellation rules) & idempotent `POST /api/orders` | **Complete** | 6-thread concurrent idempotency test + illegal transition tests |
| **M3** | Rider 5s GPS pings on Redis GEO (zero Postgres writes per ping) + 60s offline detection | **Complete** | Integration offline-eviction test + 1,800 live pings verified |
| **M4** | Async dispatch worker (Redis Streams, never in HTTP), 30s timeout fallback, zero double assignment & capacity enforcement | **Complete** | Multi-threaded double-accept, capacity=2, timeout-fallback tests + **300/300 stress orders delivered with 0 double assignments & 0 capacity violations** |
| **M5** | Live SSE tracking (`GET /api/orders/:id/track`) via Redis Pub/Sub + dynamically updating ETA | **Complete** | Real HTTP `HttpClient` SSE test verifying `snapshot`, `rider_assigned`, decreasing `eta_seconds`, clean `DELIVERED` close |
| **M6** | Signed HMAC payment webhook (`POST /api/payments/webhook`), replay rejection, idempotency, payment-gated acceptance | **Complete** | Forged/tampered/stale-timestamp `401` tests + duplicate `event.id` idempotency + unpaid `409 PAYMENT_REQUIRED` |
| **M7** | Grounded AI support (`POST /api/support/ask`) via 4 read-only Postgres/Redis tools + Ops delay classifier (`GET /api/ops/delays`) | **Complete** | Verified grounding check, Gemini function-calling + deterministic tool fallback, 11 ops delay reason codes |
| **G1** | Multi-threaded concurrency & dispatch race integration tests | **Complete** | **21 / 21** tests passing (`mvn test`) |
| **G2** | Moving rider & order stress simulator (`scripts/simulate.mjs`) | **Complete** | Verified at 100 riders / 300 orders / 120s (`300/300` delivered, `p50=3200ms`, `p95=4972ms`, `0` errors) |
| **Bonus 1** | Collinear route batching (2 orders on 1 route to 1 rider) | **Complete** | Verified in integration test + 20 batched orders in live 300-order run |
| **Bonus 2** | Surge-aware assignment & dynamic zone pricing (`GET /api/ops/surge`) | **Complete** | Verified in integration test (`1.00x–2.50x` multiplier + wider radius) |
| **Bonus 3** | Distributed Redis Lua rate limiting (`X-RateLimit-*` + `429`) | **Complete** | Verified `429` enforcement + 0 false throttles in 300-order stress test |

---

## Test Logins (Ready Out of the Box)

Four demo accounts are automatically seeded on startup (controlled by `SEED_DEMO_ACCOUNTS=true`). You can test them directly in **`/docs`** (click **Authorize** after calling `POST /api/auth/login`):

| Role | Email | Password | Notes |
| :--- | :--- | :--- | :--- |
| **Customer** | `customer@tomato.live` | `Password123!` | Place orders, track SSE, ask AI support |
| **Restaurant** | `restaurant@tomato.live` | `Password123!` | Seeded at `(12.9716, 77.5946)`; accept / mark orders `READY` |
| **Rider** | `rider@tomato.live` | `Password123!` | Capacity `2`; starts offline until first `POST /api/riders/:id/location` ping |
| **Admin (Ops)** | `admin@tomato.live` | `Password123!` | Full access including `GET /api/ops/delays` & `GET /api/ops/surge` |

For automated bulk tests, use `POST /api/eval/actors` (enabled via `ENABLE_EVAL_HOOKS=true`).

---

## Quick Start (Local Setup)

### Prerequisites
- **Java 17+**, **Maven 3.9+**, **Docker Desktop** (PostgreSQL 16 + Redis 7), **Node.js 18+/22+** (optional, for simulator)

### 1. Configure Environment
Copy `.env.example` to `.env` if customizing local values:
```bash
cp .env.example .env
```

### 2. Start PostgreSQL & Redis
```bash
docker compose up -d
```

### 3. Run the Application
```bash
mvn spring-boot:run
```
- Root URL (`/`): redirects directly to **`/docs`** (OpenAPI 3.1 Swagger UI — works in an incognito browser)
- Health check: `GET http://localhost:8080/health`
- Interactive OpenAPI docs: **`http://localhost:8080/docs`**

### 4. Run Full Unit & Multi-Threaded Concurrency Test Suite (G1)
```bash
mvn test
```

### 5. Run the 100-Rider / 200–300 Order Stress Simulator (G2)
```bash
# 200 orders, 100 moving riders
node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 200 --duration 90

# Evaluator-scale stress test: 300 orders, 100 moving riders, 2 minutes
node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 300 --duration 120
```

---

## Required API Contract & Test Hooks

| Method & Endpoint | Auth / Role | Description |
| :--- | :--- | :--- |
| `GET /` → `GET /docs` | Public | OpenAPI 3.1 Swagger UI |
| `GET /health` | Public | Postgres + Redis liveness check |
| `POST /api/auth/register` | Public | Register `customer`, `restaurant`, `rider`, `admin` |
| `POST /api/auth/login` | Public | Authenticate and receive JWT |
| `POST /api/orders` | `customer`, `admin` | Create order idempotently with `Idempotency-Key` header (`id`, `status`, `total`) |
| `GET /api/orders/:id` | Owner / Assigned Rider / `admin` | Order JSON (`id`, `status`, `total`, live rider location & ETA) |
| `POST /api/orders/:id/status` | Role-gated | Strict state machine (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, plus cancellation rules) |
| `GET /api/orders/:id/track` | Owner / `admin` | **SSE** live tracking stream (`Authorization: Bearer` or `?token=`) |
| `POST /api/riders/:id/location` | `rider` (self), `admin` | 5s GPS ping → Redis GEO + 60s heartbeat + live ETA push |
| `GET /api/riders/:id/offers` | `rider` (self), `admin` | **Test Hook:** `{"offers": [{"offer_id", "order_id", ...}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | `rider` (self), `admin` | Atomic row-locked offer acceptance |
| `POST /api/payments/webhook` | Signed HMAC | **Test Hook:** `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` |
| `POST /api/support/ask` | `customer`, `admin` | Grounded AI support Q&A via live tool calls + ops delay classification |
| `POST /api/eval/actors` | Public (flag-gated) | **Test Hook:** Bulk-creates riders, restaurants, customers near `{lat, lng}` |
| `GET /api/ops/delays` & `GET /api/ops/surge` | `admin` | Ops views for classified delays and live surge zones |

---

## Realtime Tracking Channel (`GET /api/orders/:id/track`)

Server-Sent Events (`Content-Type: text/event-stream`). Authenticate via `Authorization: Bearer <jwt>` header or `?token=<jwt>` query parameter.

- `snapshot` — sent immediately on connect with current `status`, `rider_location`, `eta_seconds`, `eta_at`, and `distance_remaining_km`.
- `status_update` — emitted whenever the order transitions state.
- `rider_assigned` — emitted immediately when a rider accepts a dispatch offer.
- `location_update` — emitted on every 5-second rider GPS ping with updated coordinates and recalculated ETA.
- `: heartbeat <unix>` — SSE comment sent every 15s to prevent proxy timeouts. Stream closes cleanly after `DELIVERED` or `CANCELLED`.

---

## Environment Variables & Cloud Deployment

See [`.env.example`](./.env.example) for the complete annotated variable list.

`CloudEnvNormalizer` automatically parses cloud-formatted `DATABASE_URL` (`postgresql://user:pass@host:port/db`) and `REDIS_URL` (`redis://...` or TLS `rediss://...`), so deploying on **Railway**, **Render**, **Fly.io**, or **Docker + Neon/Upstash** works out of the box:

```bash
docker build -t tomato-live:latest .
docker run -p 8080:8080 \
  -e DATABASE_URL="postgresql://user:pass@<pg-host>:5432/tomato_live" \
  -e REDIS_URL="rediss://default:<pass>@<redis-host>:6379" \
  -e DB_POOL_SIZE="15" \
  -e JWT_SECRET="<strong-256bit-random-secret>" \
  -e ENABLE_EVAL_HOOKS="true" \
  -e PAYMENT_WEBHOOK_SECRET="whsec_aiopen_r2_test" \
  tomato-live:latest
```

---

## AI Usage Log

This project was engineered with AI coding assistance under full human architectural direction, code review, and empirical verification:

1. **Architecture & Scaffolding:** Used AI to draft the modular Spring Boot 3.4 project layout, Flyway SQL migration (`V1__initial_schema.sql`), OpenAPI config, and domain DTOs from our agreed design blueprint (`ARCHITECTURE.md`).
2. **Concurrency & Production Hardening Audit:** Used a second-pass AI audit against live PostgreSQL 16 + Redis 7 to uncover and fix real edge cases: unifying lock ordering to `orders (UUID-sorted) -> dispatch_offers -> riders` (eliminating batch-partner deadlock cycles), permitting `DispatcherType.ASYNC` for `SseEmitter`, expanding GEO candidate fetch from 60 to 500 for 100-rider fleets, fixing Redis pipeline `byte[]` decoding and `/health` connection cleanup, and implementing JPA `Persistable<UUID>`.
3. **Tests, Simulator & Documentation:** Used AI to accelerate writing unit tests, multi-threaded `CountDownLatch` concurrency integration tests (21/21 passing), the 100-rider / 300-order Node.js simulator, and traceability docs (`docs/CHANGE_LOG.md`, `docs/DECISIONS.md`, `docs/PROJECT_EXPLAINER.md`, `docs/WALKTHROUGH_PREP.md`).
4. **Human Ownership:** All architectural trade-offs, database invariants, lock hierarchies, webhook security choices, live test executions, and deployment configurations were reviewed, tested, and verified end-to-end.

---

## Additional Documentation
- [`ARCHITECTURE.md`](./ARCHITECTURE.md) — System diagram, data model, concurrency proof, and trade-offs
- [`docs/DECISIONS.md`](./docs/DECISIONS.md) — Architectural Decision Records (ADRs)
- [`docs/CHANGE_LOG.md`](./docs/CHANGE_LOG.md) — Phase-by-phase log of every change & why
- [`docs/PROJECT_EXPLAINER.md`](./docs/PROJECT_EXPLAINER.md) — End-to-end walkthrough narrative
- [`docs/WALKTHROUGH_PREP.md`](./docs/WALKTHROUGH_PREP.md) — Direct Q&A pointers for walkthrough questions
