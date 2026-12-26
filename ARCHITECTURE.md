# Tomato Live — System Architecture

## 1. High-Level Architecture Diagram

```mermaid
flowchart LR
    Client["Customers / Restaurants / Riders / Eval Harness"] --> API["Spring Boot 3.4 API (REST + SSE)"]
    Pay["Mock Payment Provider"] -->|"POST /api/payments/webhook (HMAC-SHA256)"| API

    API -->|"Orders, State Audit, Payments, Offers (ACID + Row Locks)"| PG[("PostgreSQL 16")]
    API -->|"5s GPS Pings (GEO), 60s TTL, Rate Limit Lua"| Redis[("Redis 7")]
    API -->|"AFTER_COMMIT: XADD dispatch:orders"| Stream["Redis Stream Queue"]

    Stream -->|"XREADGROUP (8 Worker Threads)"| Worker["Async Dispatch Worker"]
    Worker -->|"GEOSEARCH + Online TTL + Surge"| Redis
    Worker -->|"Create / Expire Offers (FOR UPDATE)"| PG
    Worker -->|"ZADD dispatch:offer_timeouts (+30s)"| Timer["Lua 500ms Timeout Poller"]
    Timer -->|"Expire & Re-enqueue Next Rider"| Worker

    API -->|"Location Ping / Status Transition"| PubSub["Redis Pub/Sub (order:track:id)"]
    Worker -->|"Rider Assigned"| PubSub
    PubSub -->|"SseEmitter + Dynamic Road-Factored ETA"| SSE["GET /api/orders/:id/track"]
    SSE --> Client

    API -->|"4 Read-Only Grounded Tools"| AI["AI Support Agent + Ops Delay Classifier"]
    AI --> PG
    AI --> Redis
```

---

## 2. Core Data Model

### 2.1 PostgreSQL Schema (System of Record — `V1__initial_schema.sql`)

```mermaid
erDiagram
    USERS ||--o| RIDERS : "role=RIDER"
    USERS ||--o| RESTAURANTS : "role=RESTAURANT"
    USERS ||--o{ ORDERS : "customer_id"
    RESTAURANTS ||--o{ ORDERS : "restaurant_id"
    RIDERS ||--o{ ORDERS : "rider_id"
    ORDERS ||--o{ ORDER_STATUS_HISTORY : "audit_trail"
    ORDERS ||--o{ DISPATCH_OFFERS : "offered_to"
    RIDERS ||--o{ DISPATCH_OFFERS : "receives"
    ORDERS ||--o{ PAYMENT_EVENTS : "paid_by"
    ORDERS ||--o{ SUPPORT_INTERACTIONS : "queried_in"
```

| Table | Responsibility | Hard Database Invariants |
| :--- | :--- | :--- |
| `users` | Actor identities (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) | `UNIQUE (email)`, `CHECK (role IN (...))` |
| `restaurants` | Pickup coordinates & `avg_prep_minutes` | `CHECK (lat BETWEEN -90 AND 90)`, `CHECK (lng BETWEEN -180 AND 180)` |
| `riders` | `capacity`, `active_orders_count`, `is_online` | `CONSTRAINT chk_rider_capacity CHECK (active_orders_count >= 0 AND active_orders_count <= capacity)` |
| `orders` | Order lifecycle, payment status, pickup/dropoff coords, `surge_multiplier`, `batch_group_id`, idempotency hash | `UNIQUE INDEX uq_orders_customer_idempotency ON orders (customer_id, idempotency_key) WHERE idempotency_key IS NOT NULL` |
| `order_status_history` | Append-only state transition timestamps & actor audit log | Powers exact stage-duration diagnostics for M7 AI Support |
| `dispatch_offers` | Offer lifecycle (`PENDING`, `ACCEPTED`, `DECLINED`, `EXPIRED`, `SUPERSEDED`), `expires_at`, `is_batched` | `UNIQUE INDEX uq_offers_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING'` and `UNIQUE INDEX uq_offers_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED'` |
| `payment_events` | Verified webhook audit & deduplication | `event_id VARCHAR(255) PRIMARY KEY` (`ON CONFLICT (event_id) DO NOTHING`) |
| `support_interactions` | Grounded AI Q&A log + Ops delay classifications | Indexed by `(delay_reason_code, created_at DESC)` |

### 2.2 Redis Data Structures (Hot-Path Geospatial, Queues, Pub/Sub & Rate Limits)

| Key Pattern | Redis Type | Purpose & TTL |
| :--- | :--- | :--- |
| `riders:geo` | **GEO (Sorted Set)** | Active online rider coordinates (`GEOADD` / `GEORADIUS`). Zero Postgres writes on 5s pings. |
| `riders:heartbeat` | **Sorted Set** | Member = `riderId`, Score = `last_ping_ms`. Swept every 5s (`ZRANGEBYSCORE -inf (now - 60000)`) to evict silent riders from `riders:geo`. |
| `rider:online:<riderId>` | **String (TTL 60s)** | Instant $O(1)$ liveness check (`EXISTS`) during dispatch so a rider silent for 60.1s is excluded immediately even before the 5s sweeper ticks. |
| `rider:meta:<riderId>` | **Hash** | `{ lat, lng, speed_kmh, heading, updated_at }` for sub-millisecond ETA computation. |
| `rider:active_orders:<riderId>` | **Set** | Active `order_id`s assigned to this rider, read inside the same ping pipeline to fan out live SSE updates. |
| `dispatch:orders` | **Stream** | Durable consumer-group (`XREADGROUP`) queue decoupling HTTP `READY` transitions from async dispatch workers. |
| `dispatch:offer_timeouts` | **Sorted Set** | Member = `offerId`, Score = `expires_at_ms`. Atomically popped every 500ms via Lua script (`ZRANGEBYSCORE` + `ZREM`). |
| `dispatch:retry_orders` | **Sorted Set** | Delayed retry queue when all riders are at capacity (plus instant wake-up when any rider completes a `DELIVERED` order). |
| `order:track:<orderId>` | **Pub/Sub Channel** | Streams `status_update`, `rider_assigned`, and `location_update` + ETA across stateless API instances to `SseEmitter` clients. |
| `surge:multiplier:<zone>` / `surge:zone:<zone>` | **String / Hash** | Live ~5km grid cell `demand / supply` surge multiplier (`1.00x–2.50x`, 60s TTL). |
| `ratelimit:<bucket>:<actor>` | **String (TTL 60s)** | Atomic Lua fixed-window rate limiter keyed by authenticated `user:<id>` (or IP for unauthenticated routes). |

---

## 3. Order Lifecycle & Concurrency-Safe Dispatch Flow

```mermaid
stateDiagram-v2
    [*] --> PLACED : POST /api/orders (Idempotency-Key)
    PLACED --> ACCEPTED : payment.succeeded webhook (or Restaurant after PAID)
    ACCEPTED --> READY : Restaurant -> AFTER_COMMIT XADD dispatch:orders
    READY --> PICKED_UP : Assigned Rider
    PICKED_UP --> DELIVERED : Assigned Rider -> Release Capacity + Wake Queue

    PLACED --> CANCELLED : Customer / Restaurant / Admin
    ACCEPTED --> CANCELLED : Customer / Restaurant / Admin
    READY --> CANCELLED : Restaurant / Admin (Supersede Offers + Release Capacity)
    DELIVERED --> [*]
    CANCELLED --> [*]
```

### Zero Double Assignment, Zero Capacity Overflow & Zero Deadlocks
1. **3-Layer Invariant Defense:**
   - **Layer 1 (Serial Offer):** Partial unique index `uq_offers_one_pending_per_order` + short Redis per-order lock prevents competing active offers on the same order.
   - **Layer 2 (Pessimistic Row Locks in Strict Global Order):** Every multi-row mutation across `OfferAcceptService`, `OrderService`, and `DispatchWorker` locks rows via `SELECT ... FOR UPDATE` in the exact same partial order: **`orders` (sorted ascending by `UUID` when linking a batch partner) → `dispatch_offers` → `riders`**. Because the lock graph is strictly acyclic, PostgreSQL deadlocks cannot occur.
   - **Layer 3 (Schema Constraints):** Partial unique index `uq_offers_one_accepted_per_order` + `CHECK (active_orders_count <= capacity)` physically prevent double assignment or capacity breach even under hypothetical application bugs.
2. **Post-30s Timeout Race Safety:**
   - Both `OfferAcceptService.acceptOffer` and `OfferAcceptService.expireOfferIfPending` serialize on `SELECT ... FOR UPDATE` of the same `dispatch_offers` row.
   - If a slow rider clicks accept at `t = 30.05s` before the timeout worker executes, `acceptOffer` verifies `!offer.expiresAt.isAfter(now)` inside `TransactionTemplate`, commits `status = EXPIRED`, triggers re-dispatch to the next nearest rider, and returns `409 OFFER_EXPIRED`.

---

## 4. Key Engineering Trade-Offs

| Decision | Trade-Off Considered | Why We Chose This Design |
| :--- | :--- | :--- |
| **PostgreSQL Row Locks + Partial Unique Indexes vs. Redis Locks Alone** | Slightly higher write coordination on accept (~1–2ms row lock) vs. pure in-memory speed. | Redis locks can expire during GC pauses and cannot atomically commit order + offer + rider capacity together. PostgreSQL gives ACID proof of zero double assignment and zero capacity overflow. |
| **Redis GEO + Heartbeat ZSET vs. PostGIS** | Redis keeps only latest rider coordinates (not full historical GPS trail in SQL). | At 50,000 orders/day (~300–600 pings/sec peak), 5s SQL writes cause heavy MVCC bloat. One pipelined Redis RTT handles 50,000+ ops/sec (~80× headroom) with zero Postgres writes on the hot path. |
| **Redis Streams + Lua ZSET Timers vs. RabbitMQ / Kafka** | Simpler operational footprint vs. Kafka's multi-TB log retention. | Eliminates an extra message broker in deployment while still delivering persistent consumer-group queues, sub-second 30s timeout precision, and a 10s Postgres safety sweep for crash recovery. |
| **Server-Sent Events (`SseEmitter`) vs. WebSockets** | Unidirectional server → client only. | Order tracking is strictly server-to-client; SSE works cleanly over standard HTTP/TLS/proxies (`X-Accel-Buffering: no`, 15s heartbeats), auto-reconnects, and scales across API replicas via Redis Pub/Sub. |
| **Single Deployable with `APP_MODE=all\|api\|worker`** | Shares JVM heap when `APP_MODE=all`. | Deploys as one container cleanly today, while strict Redis Stream decoupling lets API and worker pods scale independently via env toggle without code changes. |
| **Per-User Rate Limiting After JWT Auth vs. IP-Only** | Runs after `JwtAuthFilter` rather than at L4. | Keying by `user:<id>` stops abusive clients cleanly without falsely throttling 100 riders or an automated evaluator running behind a shared NAT/IP. |
| **Grounded Tool-Calling AI Support + Deterministic Fallback** | Slight extra latency for 4 tool queries (~5–15ms) before synthesis. | Guarantees `/api/support/ask` never invents a status, always persists structured Ops delay classifications, and works reliably even when `GEMINI_API_KEY` is unset or rate-limited. |

---

## 5. Scaling Path Beyond One City
- **50k → 500k+ orders/day:** Split `APP_MODE=api` and `APP_MODE=worker` behind a load balancer; partition Redis GEO (`riders:geo:<city_id>`) and Streams (`dispatch:orders:<city_id>`) per metro zone; add PgBouncer in front of PostgreSQL; stream historical GPS breadcrumbs asynchronously to object storage/ClickHouse if analytics replay is required.
