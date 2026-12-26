# Tomato Live — Walkthrough Preparation Guide

Direct, concise answers with exact code & SQL pointers for the evaluation walkthrough.

---

## Q1: How do you prevent double assignment (and rider capacity overflow)?

**Short Answer:** Three independent layers of defense — **serial per-order offers**, **pessimistic PostgreSQL row locks in a strict global lock order**, and **database schema constraints**.

1. **Layer 1 — At Most One Active Offer Per Order (`V1__initial_schema.sql`):**
   - `CREATE UNIQUE INDEX uq_offers_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING';`
   - Plus a short Redis per-order dispatch lock (`lock:dispatch:order:<id>`) in `DispatchWorker.dispatchOrder`.
   - Result: Two riders cannot even hold competing `PENDING` offers for the same order simultaneously.
2. **Layer 2 — Atomic Transaction + Deterministic Row Lock Order (`OfferAcceptService.acceptOffer`):**
   - Locks rows via `SELECT ... FOR UPDATE` in strict global order: **`orders` (UUID-sorted when linking a batch partner) → `dispatch_offers` → `riders`**.
   - Re-checks `offer.status == PENDING`, `offer.expires_at > NOW()`, `order.rider_id IS NULL`, `order.status == READY`, and `rider.active_orders_count < rider.capacity`.
   - Because every mutating path (`OfferAcceptService`, `OrderService`, `DispatchWorker`) respects the exact same partial order (`orders < dispatch_offers < riders`), **deadlocks are impossible** — even when a batched offer links `batch_group_id` onto a partner order while that partner order is completing or cancelling concurrently.
   - Concurrent accepts on the same order serialize on the `orders` row lock (2nd sees `rider_id != null` → `409 ORDER_ALREADY_ASSIGNED`).
   - Concurrent accepts by the same rider serialize on the `riders` row lock (extra accept sees `active_orders_count >= capacity` → `409 RIDER_CAPACITY_EXCEEDED`).
3. **Layer 3 — Hard Database Constraints (Last Line of Defense in `V1__initial_schema.sql`):**
   - `CREATE UNIQUE INDEX uq_offers_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED';`
   - `CONSTRAINT chk_rider_capacity CHECK (active_orders_count >= 0 AND active_orders_count <= capacity)`
   - Even if an application bug bypassed all locks, PostgreSQL physically refuses to commit a double assignment or capacity breach.

---

## Q2: What happens when a rider accepts AFTER the 30-second timeout?

**Short Answer:** Both `OfferAcceptService.acceptOffer` and `OfferAcceptService.expireOfferIfPending` lock the exact same `dispatch_offers` row with `SELECT ... FOR UPDATE`, eliminating any race window.

- **Case A — Timeout worker ran first (normal case at `t = 30.0s`):**
  - The 500ms Lua ZSET poller in `DispatchWorker.processDueTimers` pops the expired offer atomically and calls `expireOfferIfPending`.
  - It locks the offer row, transitions `PENDING → EXPIRED`, commits, and enqueues the order back onto Redis Stream `dispatch:orders` to offer to the next nearest rider.
  - When the slow rider's `POST /api/riders/:id/offers/:offerId/accept` arrives, it locks the offer row, sees `status == EXPIRED`, and immediately returns **`409 OFFER_EXPIRED`**.
- **Case B — Rider's accept arrives at `t = 30.05s` BEFORE the timeout worker woke up:**
  - `acceptOffer` checks `!offer.getExpiresAt().isAfter(now)` inside `TransactionTemplate`.
  - It explicitly transitions the offer to `EXPIRED` and **commits that transaction** (so throwing `409` does NOT roll back the `EXPIRED` state!), immediately enqueues the order for the next rider, and returns **`409 OFFER_EXPIRED`**.
- **Case C — Rider's accept committed at `t = 29.99s`:**
  - When the timeout worker wakes up at `t = 30.00s`, it locks the offer row, sees `status == ACCEPTED`, and exits cleanly as a no-op.
- **Durability safety net:** Even if Redis restarts and loses the ZSET, `DispatchWorker.databaseSafetySweep` scans `dispatch_offers WHERE status = 'PENDING' AND expires_at <= NOW()` every 10s.

---

## Q3: How do rider location writes scale?

**Short Answer:** **Zero PostgreSQL writes** happen on the 5-second GPS hot path; everything goes into a **single pipelined Redis round-trip**.

- **Math for 50,000 orders/day:** Peak ~1,500–3,000 active riders × 1 ping/5s = **300–600 writes/sec** (simulator = 20 writes/sec).
- **What `RiderLocationService.ingestLocation` does per ping:**
  1. Executes one Redis pipeline (1 network RTT, ~0.3ms):
     - `GEOADD riders:geo <lng> <lat> <riderId>`
     - `ZADD riders:heartbeat <nowMs> <riderId>`
     - `SETEX rider:online:<riderId> 60 1`
     - `HMSET rider:meta:<riderId> lat lng speed_kmh heading updated_at`
     - `SMEMBERS rider:active_orders:<riderId>`
  2. For each active order on that rider, recomputes road-factored EMA ETA and publishes to Redis Pub/Sub `order:track:<orderId>`.
- **Headroom:** A single Redis instance handles **50,000+ pipelined writes/sec** (~80× headroom over peak city traffic).
- **60-second offline detection:** Dual-layer — `EXISTS rider:online:<id>` gives instant sub-second exclusion at 60.0s during dispatch, and a 5s sweeper (`ZRANGEBYSCORE riders:heartbeat -inf (now - 60000)`) removes stale riders from `riders:geo` so geospatial index memory stays bounded.
- **Scaling past 1 city:** Shard `riders:geo:<cityId>` per city/metro and run stateless API pods behind a load balancer; Redis Pub/Sub routes SSE frames regardless of which pod received the rider ping.

---

## Likely Follow-Up Questions

1. **Why is dispatch never inside the HTTP request?**
   - `OrderService.updateStatus` (`→ READY`) commits to Postgres and emits `OrderReadyEvent` via `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)`, which runs `XADD dispatch:orders` into Redis Streams. HTTP returns `200` immediately in ~5ms, and Redis Stream consumer groups allow scaling workers independently (`APP_MODE=worker`) without losing jobs on crashes.
2. **How do you avoid offer thundering herd when 300 orders become READY at once?**
   - `DispatchWorker.loadRiderCapacities` checks `active_orders_count + pending_offers_count < capacity` in a single SQL query (and re-checks under `FOR UPDATE` before inserting an offer), so 50 concurrent orders don't pile 50 offers onto the single nearest rider.
3. **How do you prevent forged and replayed payment webhooks?**
   - `PaymentWebhookController` reads raw `@RequestBody byte[]` (untouched wire bytes), verifies `HMAC-SHA256(secret, t + "." + rawBody)` using constant-time `MessageDigest.isEqual`, rejects stale timestamps (`|now - t| > 300s`) with `401`, and deduplicates `event_id` via `INSERT INTO payment_events ... ON CONFLICT (event_id) DO NOTHING`.
4. **How do you guarantee AI Support never invents an order status?**
   - `SupportService` executes 4 read-only backend tools (`SupportTools`) directly against Postgres and Redis, exposes them as Gemini function declarations (`GeminiToolCallingClient`), validates the final response against `verified_status`, persists structured `DelayClassifier` output for ops, and falls back to the deterministic tool-backed synthesizer if no LLM key is configured.
5. **Why does the rate limiter run AFTER JWT auth?**
   - Keying Redis rate limits by `user:<id>` instead of IP ensures 100 riders behind a shared corporate NAT or simulator host don't throttle each other, while still bounding per-actor spam with atomic Lua counters.
