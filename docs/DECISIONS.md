# Tomato Live — Architectural Decision Records (ADRs)

This document captures **why** each major architectural and engineering decision was made, alternatives considered, and concise talking points for the evaluation walkthrough.

---

## ADR-001: Java 17 + Spring Boot 3.4 (Maven) as Single Modular Deployable
- **Context:** We need an Order API, async dispatch worker, high-frequency location ingestion, realtime SSE tracking, signed payment webhooks, and AI support in one clean deployable service.
- **Decision:** Use Java 17 + Spring Boot 3.4 with Maven, organized into feature packages (`auth`, `orders`, `payments`, `locations`, `dispatch`, `tracking`, `support`, `eval`). Support `APP_MODE=all|api|worker`.
- **Why:** Strong compile-time typing, mature `@Transactional` support for PostgreSQL row locking, true OS-level multithreading for concurrent dispatch workers and race tests, native `SseEmitter`, raw `byte[]` access for HMAC verification, and Springdoc OpenAPI at `/docs`.
- **Walkthrough Talking Point:** "We run API + async worker in one deployable container (`APP_MODE=all`) for operational simplicity, while keeping dispatch strictly decoupled via Redis Streams so API and worker can be split horizontally by toggling `APP_MODE=api` and `APP_MODE=worker`."

## ADR-002: PostgreSQL Row Locks + Partial Unique Indexes for Zero Double Assignment
- **Context:** Under 100 riders and 300 orders in 2 minutes, multiple riders or parallel workers may race on the same order or the same rider's capacity.
- **Decision:** Enforce invariants with **three layers of defense**:
  1. Partial unique index `uq_offers_one_pending_per_order` (`WHERE status = 'PENDING'`) ensures at most one active offer per order.
  2. Pessimistic row locks (`SELECT ... FOR UPDATE`) in deterministic global lock order (`orders (UUID-sorted) -> dispatch_offers -> riders`) inside a single ACID transaction across offer acceptance, order cancellation/delivery, and offer creation.
  3. Partial unique index `uq_offers_one_accepted_per_order` (`WHERE status = 'ACCEPTED'`) plus `CHECK (active_orders_count >= 0 AND active_orders_count <= capacity)` on `riders`.
- **Alternatives Considered:** Redis distributed locks (Redlock) alone. Rejected as sole guard because Redis locks can expire during GC pauses and do not provide ACID guarantees with order/rider state mutations.
- **Walkthrough Talking Point:** "Even if a bug bypassed application locking, PostgreSQL physically refuses to commit two `ACCEPTED` offers for one order or increment a rider's load past `capacity`."

## ADR-003: Redis GEO + Heartbeat Sorted Set + 60s TTL Key for Rider Locations
- **Context:** Riders send GPS pings every 5 seconds. Silent riders (> 60s) must go offline automatically.
- **Decision:** Hot-path pings write ONLY to Redis in one pipelined round-trip (`GEOADD riders:geo`, `ZADD riders:heartbeat`, `SETEX rider:online:<id> 60 1`, `HSET rider:meta:<id>`). A scheduled sweeper evicts silent riders from `riders:geo` every 5 seconds, while dispatch also checks `EXISTS rider:online:<id>` for instant sub-second cutoff at 60s.
- **Alternatives Considered:** PostGIS writes on every 5s ping. Rejected because 50,000 orders/day (~300–600 pings/sec peak) creates heavy MVCC write amplification and index bloat in PostgreSQL.
- **Walkthrough Talking Point:** "Zero Postgres writes happen on the 5-second location hot path. Redis handles 50,000+ pipelined writes/sec in memory, giving >80x headroom over city peak."

## ADR-004: Redis Streams + Delayed Sorted Set for Async Dispatch & 30s Timeouts
- **Context:** Dispatch must NEVER execute inside an HTTP request; timed-out offers (30s) must fall back to the next nearest rider cleanly.
- **Decision:** On `READY`, the API writes `XADD dispatch:orders` and immediately returns `200 OK`. A background consumer group (`XREADGROUP`) executes dispatch asynchronously. Offer timeouts are scheduled in a Redis ZSET (`dispatch:offer_timeouts`, score = `expires_at_ms`) polled atomically via Lua every 500ms, backed by a PostgreSQL safety sweep.
- **Why:** Avoids deploying a separate Kafka/RabbitMQ broker while still providing durable, consumer-group-backed async queues and sub-second timeout precision.

## ADR-005: Payment Webhook Verification & Acceptance Semantics (M6)
- **Context:** `POST /api/payments/webhook` receives Stripe-style `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. Orders must only be accepted after payment succeeds; forged and replayed webhooks must be rejected.
- **Decision:**
  1. Read raw `@RequestBody byte[]` before JSON parsing so HMAC matches exact wire bytes.
  2. Constant-time comparison (`MessageDigest.isEqual`) rejects forged signatures (`401`).
  3. Timestamp tolerance window (`|now - t| <= 300s`) rejects timestamp replay attacks (`401`).
  4. `payment_events (event_id PRIMARY KEY)` via `ON CONFLICT DO NOTHING` ensures duplicate event IDs never double-process (`200` idempotent no-op).
  5. Unpaid orders cannot transition `PLACED -> ACCEPTED` (`409 PAYMENT_REQUIRED`). On `payment.succeeded`, `payment_status` becomes `PAID` and `PLACED -> ACCEPTED` transitions atomically; if the restaurant also explicitly calls `POST /api/orders/:id/status` with `ACCEPTED` on an already-paid `ACCEPTED` order, it succeeds idempotently (`200`) so both explicit-accept and auto-accept flows work seamlessly.

## ADR-006: SSE (`SseEmitter`) + Redis Pub/Sub for Live Tracking (M5)
- **Context:** Customers need live rider location, status updates, and recalculating ETA.
- **Decision:** `GET /api/orders/:id/track` uses Server-Sent Events (`text/event-stream`) backed by Redis Pub/Sub channel `order:track:<orderId>`. Supports JWT via both `Authorization: Bearer` header and `?token=` query parameter (for browser `EventSource`). Emits an immediate `snapshot` event on connect so clients never wait blindly for the next ping.
- **Why over WebSockets:** Tracking is strictly server-to-client unidirectional streaming; SSE works natively over standard HTTP/proxies, reconnects automatically, and is trivial to test with `curl`/HTTP clients.

## ADR-007: Grounded Tool-Calling AI Support with Deterministic Fallback (M7)
- **Context:** `POST /api/support/ask` must answer *"where is my order?"* / *"why is it late?"* from real order data via tool calls, never inventing a status, and classify delay reasons for ops.
- **Decision:** Implement 4 read-only backend tools (`get_order_details`, `get_order_timeline`, `get_live_tracking`, `get_dispatch_diagnostics`) + a deterministic Ops Delay Classifier. When `GEMINI_API_KEY` is configured, Gemini drives multi-turn function calling against those tools, followed by a grounding check against `verified_status`. When no key is configured, the same 4 tools execute and format a grounded response so tests never break offline.
