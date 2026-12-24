# Tomato Live — Backend Design & Implementation Document (Java + Spring Boot)

> **Purpose:** Complete architecture and implementation blueprint for **Tomato Live** using **Java 17 + Spring Boot 3.4 (Maven)**. Every technical decision includes *why* it was chosen so you can clearly explain it during the walkthrough. Once approved, every build phase will be logged in `docs/CHANGE_LOG.md`, `docs/DECISIONS.md`, and `docs/WALKTHROUGH_PREP.md`.

---

## 1. Split Tech Stack Breakdown

### 1.1 Backend (API, Auth, Worker, Realtime)
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **Language & Runtime** | **Java 17** (verified installed: OpenJDK 17.0.2) | Strongly typed, true multi-threaded concurrency, mature production ecosystem. |
| **Framework** | **Spring Boot 3.4.x** (`spring-boot-starter-web`) | Clean modular architecture, battle-tested DI/transactions (`@Transactional`), native SSE (`SseEmitter`), and single-JAR deployability. |
| **Build Tool** | **Apache Maven 3.9.6** (verified installed) | Predictable dependency resolution and universal CI/Docker support. |
| **Auth & RBAC (M1)** | **Spring Security 6** + **JJWT (`0.12.6`)** | Stateless JWT authentication with role checks (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) via method security (`@PreAuthorize`). |
| **Validation & Errors (M1)** | **Jakarta Bean Validation** (`@Valid`) + `@RestControllerAdvice` | Strict input validation mapped to one consistent JSON error envelope across every 4xx/5xx error. |
| **OpenAPI Docs (`/docs`)** | **Springdoc OpenAPI** (`springdoc-openapi-starter-webmvc-ui`) | Auto-generates OpenAPI 3.1 spec and serves interactive Swagger UI directly at `/docs`. |
| **Webhook Security (M6)** | Spring `@RequestBody byte[]` + `javax.crypto.Mac` (`HmacSHA256`) + `MessageDigest.isEqual` | Reads exact raw bytes before JSON parsing so HMAC-SHA256 verification never breaks on key order/whitespace; constant-time comparison prevents timing attacks. |
| **Rate Limiting (Bonus)** | Redis-backed Sliding-Window `OncePerRequestFilter` (Lua script) | Distributed rate limiting returning `429 Too Many Requests` + `X-RateLimit-*` headers in the consistent error envelope. |

### 1.2 Database (System of Record)
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **Primary RDBMS** | **PostgreSQL 16** | ACID transactions, row-level locking (`SELECT ... FOR UPDATE`), `CHECK` constraints, and **partial unique indexes** that enforce zero double assignment and rider capacity at the database level. |
| **Data Access** | **Spring Data JPA (Hibernate)** + **JdbcTemplate** where explicit native locks/upserts shine | Fast development for CRUD + crystal-clear SQL control (`FOR UPDATE`, `ON CONFLICT DO NOTHING`) on critical race paths. |
| **Schema Migrations** | **Flyway** (`flyway-core` + `flyway-database-postgresql`) | Versioned, repeatable SQL migrations (`V1__init.sql`) executed automatically on startup. |

### 1.3 Cache, Geospatial Store, Async Queue & Realtime Pub/Sub
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **Engine** | **Redis 7** via **Spring Data Redis (Lettuce)** | One high-speed in-memory engine handles 4 critical workloads without needing extra brokers (RabbitMQ/Kafka) in deployment. |
| **Location Store (M3)** | Redis **GEO** (`riders:geo`) + **Heartbeat ZSET** (`riders:heartbeat`) + **60s TTL Key** (`rider:online:<id>`) | Handles 5-second rider pings with **zero Postgres writes**; 60s offline detection is both instant (`EXISTS`) and automatically cleaned from GEO index every 5s. |
| **Async Dispatch Queue (M4)** | **Redis Streams** (`dispatch:orders` consumer group) + **Redis Delayed ZSET** (`dispatch:offer_timeouts`) | Completely decoupled from HTTP request threads; persistent across restarts; supports multiple worker instances and precise 30-second offer expiry. |
| **Realtime Gateway (M5)** | **Redis Pub/Sub** (`order:track:<orderId>`) → Spring **`SseEmitter`** | Scales horizontally across API replicas; pushes live status, rider location, and recalculated ETA to `GET /api/orders/:id/track`. |

### 1.4 AI Support Layer (M7)
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **LLM Integration** | **Gemini API (Function/Tool Calling)** via Spring `RestClient` | Zero heavy SDK lock-in on Java 17; executes real read-only backend tools (`get_order_details`, `get_order_timeline`, `get_live_tracking`, `get_dispatch_diagnostics`) so answers are always grounded in live DB/Redis data. |
| **Ops Delay Classifier** | Deterministic metric rules + LLM synthesis + **strict grounding fallback** | Classifies exact delay reasons for ops (`RESTAURANT_PREP_DELAY`, `NO_RIDERS_AVAILABLE`, `DISPATCH_OFFER_TIMEOUTS`, etc.) and still returns 100% grounded answers even if no LLM API key is configured in CI. |

### 1.5 Frontend (Scope Confirmation)
| Decision | Details |
| :--- | :--- |
| **API-Only (Confirmed)** | No separate frontend needed — the brief states *"A frontend is optional; the API is what we test."* Interactive API exploration and walkthrough demos are served natively via **Springdoc OpenAPI / Swagger UI at `/docs`**. |

### 1.5b Payment Webhook Acceptance Semantics (M6 — Confirmed)
- Orders start in `PLACED` with `payment_status = 'PENDING'`.
- Calling `POST /api/orders/:id/status` with `{"status": "ACCEPTED"}` before payment succeeds is **rejected (`409 PAYMENT_REQUIRED`)**.
- Valid `POST /api/payments/webhook` (`type: "payment.succeeded"`) verifies raw-body `HMAC-SHA256` + timestamp freshness (`|now - t| <= 300s`, rejecting forged/stale requests with `401`), records `event.id` idempotently in `payment_events`, marks `payment_status = 'PAID'`, and transitions `PLACED → ACCEPTED`.
- If a restaurant subsequently calls `POST /api/orders/:id/status` with `{"status": "ACCEPTED"}` on an already-paid `ACCEPTED` order, it returns `200 OK` idempotently (so both webhook-auto-accept and explicit-restaurant-accept test flows succeed cleanly).

### 1.6 Testing, Concurrency Verification & Load Simulator (G1 & G2)
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **Unit & Integration Race Tests (G1)** | **JUnit 5 + SpringBootTest + MockMvc + `ExecutorService` / `CountDownLatch`** | True multi-threaded Java race tests hammering `accept`, `idempotency`, and `30s timeout` concurrently against real Postgres + Redis. |
| **Load & Movement Simulator (G2)** | **Zero-dependency Node 22 script (`scripts/simulate.mjs`)** (or Java CLI runner) | Spawns 100 moving riders (5s pings) + 200–300 orders over 2 minutes against local or deployed URLs and asserts **0 double assignments** & **0 capacity violations**. |

### 1.7 DevOps & Deployment
| Component | Technology | Why Chosen |
| :--- | :--- | :--- |
| **Local Dev** | **Docker Compose** (`postgres:16`, `redis:7`) | One command (`docker compose up -d`) brings up Postgres + Redis locally. |
| **Production Deploy** | **Multi-stage `Dockerfile`** (Maven build → Eclipse Temurin 17 JRE Alpine) | Single deployable container for Render / Railway / Fly.io, with `APP_MODE=all|api|worker` flag so API and Worker can run together or scale independently. |

---

## 2. Project Structure

Location: `C:\Users\Bhuvan Chandran S\.gemini\antigravity\scratch\tomato-live`

```text
tomato-live/
├── docs/
│   ├── DESIGN_AND_IMPLEMENTATION.md   # Architecture blueprint
│   ├── DECISIONS.md                   # ADRs (why every choice was made)
│   ├── CHANGE_LOG.md                  # Phase-by-phase log of every file & reason
│   └── WALKTHROUGH_PREP.md            # Cheat sheet for walkthrough questions
├── src/
│   ├── main/
│   │   ├── java/com/tomato/live/
│   │   │   ├── TomatoLiveApplication.java
│   │   │   ├── config/                # Security, Redis, OpenAPI, Async, AppProperties
│   │   │   ├── common/                # ErrorResponse, GlobalExceptionHandler, GeoUtils/ETA, RateLimitFilter
│   │   │   ├── auth/                  # JWT service, AuthFilter, AuthController, User entity/repo
│   │   │   ├── orders/                # Order entity/repo, StateMachine, OrderService, OrderController
│   │   │   ├── payments/              # HmacVerifier, PaymentWebhookController, PaymentService
│   │   │   ├── locations/             # RiderLocationService (Redis GEO + 60s heartbeat), Sweeper, Controller
│   │   │   ├── dispatch/              # DispatchQueue (Redis Streams), DispatchWorker, TimeoutScheduler,
│   │   │   │                          # OfferAcceptService (FOR UPDATE tx), BatchingScorer, SurgeService
│   │   │   ├── tracking/              # TrackingPubSubBridge, SseTrackingService, TrackingController
│   │   │   ├── support/               # SupportTools, DelayClassifier, GeminiToolClient, SupportController
│   │   │   └── eval/                  # EvalActorsController (gated by app.eval.enabled)
│   │   └── resources/
│   │       ├── application.yml
│   │       ├── db/migration/
│   │       │   └── V1__initial_schema.sql
│   │       └── static/                # Optional lightweight Leaflet live-tracking demo UI
│   └── test/
│       └── java/com/tomato/live/
│           ├── unit/                  # StateMachineTest, HmacVerifierTest, EtaTest, DelayClassifierTest
│           └── integration/           # DispatchRaceIntegrationTest, WebhookIntegrationTest, TrackingSseTest, SupportTest
├── scripts/
│   └── simulate.mjs                   # G2: 100 moving riders, 200-300 orders stress simulator
├── docker-compose.yml
├── Dockerfile
├── pom.xml
└── README.md
```

---

## 3. High-Level System Architecture

```mermaid
flowchart LR
    Client["Customers / Restaurants / Riders / Eval Tests"] --> API["Spring Boot 3.4 API"]
    Webhook["Payment Provider"] --> API

    API -->|"Orders, Offers, Payments (ACID)"| PG[("PostgreSQL 16")]
    API -->|"GEOADD / Heartbeat / RateLimit"| Redis[("Redis 7")]
    API -->|"XADD dispatch:orders"| Stream["Redis Stream Queue"]

    Stream -->|"XREADGROUP"| Worker["Async Dispatch Worker"]
    Worker -->|"GEOSEARCH + Online + Surge"| Redis
    Worker -->|"Create Offer (PENDING)"| PG
    Worker -->|"ZADD dispatch:offer_timeouts (+30s)"| Timer["Timeout Scheduler"]
    Timer -->|"Expire & Re-enqueue"| Worker

    API -->|"Location Ping / Status Change"| PubSub["Redis Pub/Sub"]
    Worker -->|"Rider Assigned"| PubSub
    PubSub -->|"SseEmitter + Dynamic ETA"| Tracking["GET /api/orders/:id/track"]
    Tracking --> Client

    API -->|"Grounded Tool Calls"| AI["AI Support Agent (M7)"]
    AI --> PG
    AI --> Redis
```

---

## 4. Core Data Model (PostgreSQL — `V1__initial_schema.sql`)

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

### Database-Enforced Invariants (Defense in Depth)
1. **Zero capacity overflow:**
   `riders` table has `CHECK (active_orders_count >= 0 AND active_orders_count <= capacity)`.
2. **At most one active pending offer per order:**
   `CREATE UNIQUE INDEX uq_offers_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING';`
3. **Zero double assignment (impossible even under bugs):**
   `CREATE UNIQUE INDEX uq_offers_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED';`
4. **Idempotent order creation:**
   `CREATE UNIQUE INDEX uq_orders_customer_idempotency ON orders (customer_id, idempotency_key) WHERE idempotency_key IS NOT NULL;`
5. **Idempotent payment webhooks:**
   `payment_events (event_id TEXT PRIMARY KEY)` prevents duplicate processing atomically via `INSERT ... ON CONFLICT DO NOTHING`.

---

## 5. Concurrency-Safe Dispatch & Offer Timeout (Walkthrough Q1 & Q2)

```mermaid
sequenceDiagram
    participant R as Restaurant API
    participant Q as Redis Stream
    participant W as Dispatch Worker
    participant Redis as Redis GEO & Online
    participant PG as PostgreSQL (Row Locks)
    participant Rider as Rider Accept API

    R->>PG: Transition Order -> READY
    R->>Q: XADD dispatch:orders (async)
    R-->>R: HTTP 200 OK immediately

    W->>Q: XREADGROUP consume job
    W->>Redis: GEOSEARCH riders:geo (3->5->10->25km) + EXISTS rider:online
    W->>PG: Filter capacity (active + pending < capacity) & pick best candidate
    W->>PG: INSERT dispatch_offers (PENDING, expires_at = NOW + 30s)
    W->>Redis: ZADD dispatch:offer_timeouts (expires_at_ms, offerId)

    alt Rider accepts before 30s
        Rider->>PG: @Transactional -> Lock offer, order, rider FOR UPDATE
        PG->>PG: Check PENDING & expires_at > NOW & rider_id IS NULL & active < capacity
        PG->>PG: Offer=ACCEPTED, Order.rider_id=riderId, Rider.active += 1
        PG-->>Rider: COMMIT -> 200 OK
        Rider->>Redis: SADD rider:active_orders + PUBLISH rider_assigned
    else Rider accepts AFTER 30s timeout
        W->>PG: Lock offer FOR UPDATE -> Set EXPIRED -> COMMIT -> XADD next attempt
        Rider->>PG: Lock offer FOR UPDATE -> Sees EXPIRED (or expires_at <= NOW) -> 409 OFFER_EXPIRED
    end
```

### How All 3 Walkthrough Questions Are Answered
1. **How do you prevent double assignment?**
   Three layers: (a) partial unique index ensuring only 1 `PENDING` offer per order at a time, (b) pessimistic row locks (`SELECT ... FOR UPDATE`) in deterministic lock order (`dispatch_offers → orders → riders`) inside a single Postgres transaction, and (c) database-level partial unique index `uq_offers_one_accepted_per_order` + `CHECK (active_orders_count <= capacity)`.
2. **What happens when a rider accepts after the 30s timeout?**
   Both the Accept endpoint and the 30s Timeout Worker acquire `SELECT ... FOR UPDATE` on the same `dispatch_offers` row. If the timeout won, Accept sees `status = 'EXPIRED'` and returns `409 OFFER_EXPIRED`. Even if Accept arrives at `30.05s` before the timeout worker executes, Accept checks `expires_at <= NOW()` using Postgres server time, marks it `EXPIRED`, triggers re-dispatch, and rejects with `409 OFFER_EXPIRED`.
3. **How do location writes scale?**
   5-second GPS pings NEVER write to PostgreSQL. Each ping runs one Redis pipeline (`GEOADD` + `ZADD heartbeat` + `SETEX online 60` + `HSET meta` + `SMEMBERS active_orders`), taking < 1 ms and easily handling 50,000+ writes/sec (vs. ~300–600/sec peak city load). Silent riders expire automatically via 60s TTL + 5s sweeper.

---

## 6. Exact Required API Contract & Test Hooks

| Endpoint | Purpose & Contract Details |
| :--- | :--- |
| `GET /docs` | Interactive OpenAPI 3.1 Swagger UI |
| `POST /api/auth/register`, `POST /api/auth/login` | JWT issuing for `customer`, `restaurant`, `rider`, `admin` |
| `POST /api/orders` | Supports `Idempotency-Key` header; returns JSON including `id`, `status`, `total` |
| `GET /api/orders/:id` | Returns order JSON (`id`, `status`, `total`, `payment_status`, `rider_id`, live `rider_location`, `eta_seconds`, `status_history`) |
| `POST /api/orders/:id/status` | Enforces `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` + cancellation rules; triggers async dispatch on `READY` |
| `GET /api/orders/:id/track` | SSE stream (`snapshot`, `status_update`, `rider_assigned`, `location_update` with live ETA, `heartbeat`); accepts Bearer header or `?token=` |
| `POST /api/riders/:id/location` | 5s GPS ping → Redis GEO + 60s heartbeat + publishes live ETA to active order SSE channels |
| `GET /api/riders/:id/offers` | **Test Hook:** returns `{"offers": [{"offer_id", "order_id", ...}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | Atomic lock-safe offer acceptance |
| `POST /api/payments/webhook` | **Test Hook:** `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`, secret `whsec_aiopen_r2_test` |
| `POST /api/support/ask` | **M7:** Grounded AI Q&A via live tool calls + ops delay reason classification |
| `POST /api/eval/actors` | **Test Hook (env-flag gated):** `{"riders", "restaurants", "customers", "near": {"lat", "lng"}, "rider_capacity"}` → exact required JSON |

---

## 7. Phased Implementation Plan (With Continuous Change Logging)

Every phase updates `docs/CHANGE_LOG.md` with **what changed, files touched, why it was done, and walkthrough talking points**:

1. **Phase 1 — Project Scaffold, Docker Infra, Flyway Schema & Docs:** Maven project (`pom.xml`), `docker-compose.yml` (Postgres 16 + Redis 7), `V1__initial_schema.sql`, Springdoc `/docs`, consistent `@RestControllerAdvice` error envelope, `docs/DECISIONS.md`, `docs/CHANGE_LOG.md`.
2. **Phase 2 — Auth, RBAC & Eval Hook (M1 + Hook):** Spring Security + JJWT, role enforcement, `POST /api/eval/actors` gated by `ENABLE_EVAL_HOOKS=true`.
3. **Phase 3 — Orders, Idempotency, State Machine & Payment Webhook (M2 + M6):** `POST /api/orders` (with `Idempotency-Key`), `GET /api/orders/:id`, `POST /api/orders/:id/status`, raw-body HMAC `POST /api/payments/webhook` with replay protection.
4. **Phase 4 — Rider Locations & 60s Offline Detection (M3):** `POST /api/riders/:id/location` on Redis GEO + heartbeat ZSET + 60s TTL + background offline sweeper.
5. **Phase 5 — Async Dispatch Worker, Concurrency Safety, Batching & Surge (M4 + Bonus):** Redis Streams worker, expanding-radius search, 30s timeout ZSET scheduler, row-locked `accept`, `GET /api/riders/:id/offers`, route batching, and geohash surge scoring.
6. **Phase 6 — Live SSE Tracking & Dynamic ETA (M5):** Redis Pub/Sub → `SseEmitter` at `GET /api/orders/:id/track` + road-factored EMA ETA updates on every ping.
7. **Phase 7 — AI Support, Ops Delay Classifier & Rate Limiting (M7 + Bonus):** `POST /api/support/ask` (Gemini tool calling + deterministic grounded fallback + ops delay classifier) + Redis sliding-window rate limiter.
8. **Phase 8 — Concurrency Race Tests, 100-Rider/300-Order Simulator, Optional UI & Walkthrough Prep (G1 + G2):** Multi-threaded JUnit 5 race tests, `scripts/simulate.mjs`, `Dockerfile`, `README.md`, optional static live map UI, and `docs/WALKTHROUGH_PREP.md`.
