# Tomato Live — Architecture & Technical Specification

> **Stack:** Java 21 · Spring Boot 3 · PostgreSQL 16 · Redis 7 (GEO, Streams, Pub/Sub, Rate Limit) · Gemini API (Function Calling) · React + TypeScript + Vite + Tailwind + Leaflet

---

## 1. High-Level System Architecture

Tomato Live is structured as a **modular monolith** with strict module boundaries and asynchronous queue-driven dispatch. HTTP request threads never perform rider matching or dispatch.

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider / Eval] -->|HTTPS + JWT| G[API Gateway / Rate Limiter]
    G --> O[Order & Auth Module]
    G --> R[Rider & Location Module]
    G --> P[Payment Webhook Module]
    G --> S[AI Support Module]

    O -->|JPA TX| PG[(PostgreSQL 16)]
    P -->|HMAC + Idempotency TX| PG
    R -->|GEOADD + 60s Heartbeat| RD[(Redis 7)]
    O -->|XADD dispatch:orders| RD

    RD -->|XREADGROUP| DW[Async Dispatch Worker]
    DW -->|SELECT FOR UPDATE + GEORADIUS| PG
    DW -->|ZADD offer:expirations| RD

    EXP[Offer Expiry & Offline Sweepers] -->|30s timeout / 60s silent| RD
    EXP -->|Re-enqueue / Mark Offline| PG

    R -->|Publish location| RD
    DW -->|Publish status/assignment| RD
    RD -->|Pub/Sub order:track:id| SSE[SSE Tracking Gateway]
    SSE -->|text/event-stream| C
    S -->|Function Calling| GM[Gemini API]
```

### Core Modules (Java Packages under `com.tomatolive`)
1. `config` — Security (JWT filter), OpenAPI (`/docs`), Redis, Async/Scheduler, RateLimit filter, GlobalExceptionHandler.
2. `auth` — Users, JWT token issuance/validation, role enforcement (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`).
3. `order` — Order creation (with `Idempotency-Key`), strict state machine, status transitions, cancellation rules.
4. `payment` — Webhook signature verification (`X-Signature`), replay protection, idempotent event processing.
5. `rider` — High-frequency location ingestion, Redis GEO indexing, 60s heartbeat & offline detection.
6. `dispatch` — Redis Streams consumer, radius search, surge & batching scoring, pessimistic-locked offer creation & acceptance, 30s expiry & re-dispatch.
7. `tracking` — SSE emitter registry, Redis Pub/Sub bridge, dynamic Haversine + EWMA speed ETA calculator.
8. `support` — Gemini API integration with strict DB-grounded function calling & ops delay classification.
9. `eval` — Test hook `POST /api/eval/actors` (gated by `APP_EVAL_ENABLED=true`).

---

## 2. PostgreSQL Data Model, Indexes & Constraints

All primary keys are `UUID` (generated application-side or `gen_random_uuid()`). Timestamps are `TIMESTAMPTZ` in UTC.

### 2.1 Tables & Columns

#### `users`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `UUID` | `PK` | |
| `email` | `VARCHAR(255)` | `UNIQUE, NOT NULL` | |
| `password_hash` | `VARCHAR(255)` | `NOT NULL` | BCrypt |
| `role` | `VARCHAR(20)` | `NOT NULL` | `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN` |
| `name` | `VARCHAR(120)` | `NOT NULL` | |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |

#### `restaurants`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `UUID` | `PK` | |
| `owner_user_id` | `UUID` | `FK -> users(id), NOT NULL` | |
| `name` | `VARCHAR(150)` | `NOT NULL` | |
| `lat` | `DOUBLE PRECISION` | `NOT NULL` | |
| `lng` | `DOUBLE PRECISION` | `NOT NULL` | |
| `zone_id` | `VARCHAR(64)` | `NOT NULL` | Grid/geohash cell for surge |

#### `riders`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `UUID` | `PK` | |
| `user_id` | `UUID` | `FK -> users(id), UNIQUE, NOT NULL` | |
| `capacity` | `INT` | `NOT NULL, CHECK (capacity >= 1)` | Default `2` |
| `active_orders` | `INT` | `NOT NULL, DEFAULT 0, CHECK (active_orders >= 0 AND active_orders <= capacity)` | **DB-level capacity guard** |
| `is_online` | `BOOLEAN` | `NOT NULL, DEFAULT false` | |
| `current_lat` | `DOUBLE PRECISION` | | Last known lat |
| `current_lng` | `DOUBLE PRECISION` | | Last known lng |
| `avg_speed_kmh` | `DOUBLE PRECISION` | `NOT NULL, DEFAULT 25.0` | EWMA speed for ETA |
| `last_seen_at` | `TIMESTAMPTZ` | | Updated on location ping |
| `version` | `BIGINT` | `NOT NULL, DEFAULT 0` | Optimistic lock backup |

#### `orders`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `UUID` | `PK` | |
| `customer_id` | `UUID` | `FK -> users(id), NOT NULL` | |
| `restaurant_id` | `UUID` | `FK -> restaurants(id), NOT NULL` | |
| `assigned_rider_id` | `UUID` | `FK -> riders(id), NULL` | Set atomically on offer accept |
| `status` | `VARCHAR(20)` | `NOT NULL` | `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED` |
| `payment_status` | `VARCHAR(20)` | `NOT NULL, DEFAULT 'PENDING'` | `PENDING`, `SUCCEEDED`, `FAILED` |
| `total` | `NUMERIC(10,2)` | `NOT NULL, CHECK (total >= 0)` | Required in `GET /api/orders/:id` |
| `items_json` | `JSONB` | `NOT NULL` | Order line items |
| `pickup_lat` | `DOUBLE PRECISION` | `NOT NULL` | Restaurant coords |
| `pickup_lng` | `DOUBLE PRECISION` | `NOT NULL` | |
| `dropoff_lat` | `DOUBLE PRECISION` | `NOT NULL` | Customer coords |
| `dropoff_lng` | `DOUBLE PRECISION` | `NOT NULL` | |
| `idempotency_key` | `VARCHAR(128)` | `NOT NULL` | Scoped per customer |
| `delay_reason` | `VARCHAR(64)` | `NULL` | Ops classification |
| `surge_multiplier` | `NUMERIC(4,2)` | `NOT NULL, DEFAULT 1.00` | Bonus: surge pricing/priority |
| `placed_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |
| `accepted_at` | `TIMESTAMPTZ` | | |
| `ready_at` | `TIMESTAMPTZ` | | |
| `picked_up_at` | `TIMESTAMPTZ` | | |
| `delivered_at` | `TIMESTAMPTZ` | | |
| `cancelled_at` | `TIMESTAMPTZ` | | |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |

**Critical Indexes on `orders`:**
- `UNIQUE (customer_id, idempotency_key)` — guarantees idempotent order creation under concurrent retries.
- `INDEX idx_orders_status_ready (status, ready_at)` — fast lookup for delayed/unassigned orders.
- `INDEX idx_orders_rider_active (assigned_rider_id, status)` — fast lookup for rider's current active orders (batching & tracking).

#### `dispatch_offers`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `UUID` | `PK` | `offer_id` |
| `order_id` | `UUID` | `FK -> orders(id), NOT NULL` | |
| `rider_id` | `UUID` | `FK -> riders(id), NOT NULL` | |
| `status` | `VARCHAR(20)` | `NOT NULL` | `PENDING`, `ACCEPTED`, `EXPIRED`, `DECLINED`, `CANCELLED` |
| `attempt_number` | `INT` | `NOT NULL, DEFAULT 1` | |
| `is_batched` | `BOOLEAN` | `NOT NULL, DEFAULT false` | Bonus: 2-order route batching |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | `created_at + 30 seconds` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |
| `responded_at` | `TIMESTAMPTZ` | `NULL` | |

**Critical Indexes on `dispatch_offers`:**
- `UNIQUE INDEX uq_one_pending_offer_per_order ON dispatch_offers(order_id) WHERE status = 'PENDING'` — **prevents two riders from simultaneously holding a pending offer for the same order.**
- `UNIQUE INDEX uq_one_accepted_offer_per_order ON dispatch_offers(order_id) WHERE status = 'ACCEPTED'` — **hard DB guarantee against double assignment.**
- `INDEX idx_offers_rider_pending (rider_id, status, expires_at)` — fast `GET /api/riders/:id/offers`.

#### `payment_events`
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `event_id` | `VARCHAR(128)` | `PK` | Webhook `id` field |
| `order_id` | `UUID` | `FK -> orders(id), NOT NULL` | |
| `event_type` | `VARCHAR(64)` | `NOT NULL` | e.g. `payment.succeeded` |
| `amount` | `NUMERIC(10,2)` | `NOT NULL` | |
| `processed_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |

#### `order_events` (Audit Log for AI Support & Ops)
| Column | Type | Constraints | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | `PK` | |
| `order_id` | `UUID` | `FK -> orders(id), NOT NULL` | |
| `event_type` | `VARCHAR(64)` | `NOT NULL` | e.g., `STATUS_CHANGED`, `OFFER_SENT`, `OFFER_EXPIRED`, `RIDER_ASSIGNED` |
| `details` | `JSONB` | `NOT NULL` | Metadata (riderId, attempt, reason) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL, DEFAULT now()` | |

---

## 3. Order State Machine & Lifecycle Rules

### Legal Transitions
```
PLACED ──(payment.succeeded webhook)──► ACCEPTED
PLACED / ACCEPTED / READY ────────────► CANCELLED
ACCEPTED ──(restaurant marks ready)───► READY      (triggers XADD dispatch:orders)
READY ──(rider picks up)──────────────► PICKED_UP  (requires assigned_rider_id != null)
PICKED_UP ──(rider delivers)──────────► DELIVERED  (decrements rider.active_orders)
```

- **Strict Enforcement:** Any transition not in the allowed matrix throws `409 Conflict` (`INVALID_STATE_TRANSITION`).
- **Payment Guard:** `PLACED -> ACCEPTED` is **rejected** via `POST /api/orders/:id/status` unless `payment_status == 'SUCCEEDED'` (or triggered directly by verified `POST /api/payments/webhook`).
- **Cancellation Rules:**
  - `CUSTOMER` or `RESTAURANT` or `ADMIN` may cancel in `PLACED`, `ACCEPTED`, or `READY`.
  - Cannot cancel once `PICKED_UP` or `DELIVERED` (`409 Conflict`).
  - If cancelled while `READY` and an offer is `PENDING` or `ACCEPTED`, mark offer `CANCELLED` and decrement `rider.active_orders` if already assigned.

---

## 4. Concurrency-Safe Dispatch & Redis Design

### 4.1 Redis Keyspace
| Key / Stream | Type | Purpose | TTL / Retention |
|---|---|---|---|
| `riders:geo` | `GEO` (`ZSET`) | Live online rider coordinates | Updated every 5s; removed on offline |
| `rider:heartbeat:{riderId}` | `STRING` | Value = epoch ms of last ping | `60s` TTL |
| `rider:last_pos:{riderId}` | `HASH` | `lat`, `lng`, `ts`, `speed_kmh` | `120s` TTL |
| `dispatch:orders` | `STREAM` | Queue of `READY` orders awaiting dispatch | Consumer group `dispatch-workers` |
| `offer:expirations` | `ZSET` | Member = `offerId`, Score = `expiresAtEpochMs` | Swept every 1s |
| `dispatch:excluded:{orderId}` | `SET` | Rider IDs who declined/timed out for this order | `1h` TTL |
| `order:track:{orderId}` | `PUBSUB` | Real-time tracking events for SSE | Ephemeral |
| `ratelimit:{key}:{bucket}` | `STRING` | Sliding/fixed window rate limit counter | `60s` TTL |

### 4.2 Preventing Double Assignment & Capacity Violations
1. **Dispatch Worker (`XREADGROUP` on `dispatch:orders`):**
   - Reads `orderId`, opens DB transaction.
   - Acquires `SELECT * FROM orders WHERE id = :orderId FOR UPDATE`.
   - Verifies `status == 'READY'` and `assigned_rider_id IS NULL`.
   - Verifies no `PENDING` offer exists (`uq_one_pending_offer_per_order`).
   - Queries `riders:geo` (`GEORADIUS` 3km -> 6km -> 12km) for nearby riders, filtering out `dispatch:excluded:{orderId}` and checking `rider:heartbeat:{riderId}` exists.
   - Scores candidate riders:
     - **Standard:** `active_orders == 0`, sorted by distance (and surge priority).
     - **Bonus (Route Batching):** If no free rider is within 3km, consider riders with `active_orders == 1 < capacity` whose current order's pickup/dropoff is within 1.5km detour of the new order.
   - Inserts `dispatch_offers` (`status = 'PENDING'`, `expires_at = now() + 30s`), adds to `offer:expirations` ZSET, logs `order_events`.
2. **Offer Acceptance (`POST /api/riders/:id/offers/:offerId/accept`):**
   - Opens `@Transactional` block.
   - Locks **in deterministic order** (`orders` -> `riders` -> `dispatch_offers`) to prevent deadlocks:
     1. `SELECT * FROM dispatch_offers WHERE id = :offerId FOR UPDATE` -> verify `rider_id == :id`, `status == 'PENDING'`, and `now() <= expires_at`. (If `now() > expires_at` or `status == 'EXPIRED'`, return `409 OFFER_EXPIRED`!)
     2. `SELECT * FROM orders WHERE id = :orderId FOR UPDATE` -> verify `status == 'READY'` and `assigned_rider_id IS NULL`.
     3. `SELECT * FROM riders WHERE id = :riderId FOR UPDATE` -> verify `active_orders < capacity` and `is_online == true`. (If full, return `409 RIDER_CAPACITY_EXCEEDED`).
   - Atomically update:
     - `dispatch_offers.status = 'ACCEPTED'`, `responded_at = now()`
     - `orders.assigned_rider_id = :riderId`
     - `riders.active_orders = active_orders + 1`
   - Remove `offerId` from `offer:expirations`, publish `RIDER_ASSIGNED` to `order:track:{orderId}`.
3. **30-Second Offer Timeout:**
   - A scheduled sweeper runs every 1 second: `ZRANGEBYSCORE offer:expirations 0 <nowMs>`.
   - For each expired `offerId`: locks offer row `FOR UPDATE`; if still `PENDING`, marks `EXPIRED`, adds `riderId` to `dispatch:excluded:{orderId}`, and `XADD dispatch:orders` to immediately offer to the next nearest rider.

### 4.3 Rider Location Ingestion & 60s Offline Detection
- `POST /api/riders/:id/location` updates:
  - Redis `GEOADD riders:geo lng lat riderId`
  - Redis `SETEX rider:heartbeat:{riderId} 60 <nowMs>`
  - Computes instantaneous speed from `rider:last_pos:{riderId}` -> updates EWMA speed.
  - Marks `riders.is_online = true`, `last_seen_at = now()` (async/batched DB write or lightweight update).
  - For each active order assigned to this rider (`READY` or `PICKED_UP`), calculates updated ETA and publishes `rider_location` + `eta_update` to `order:track:{orderId}`.
- **Offline Sweeper (every 10s):**
  - Queries DB `riders WHERE is_online = true AND last_seen_at < now() - interval '60 seconds'`.
  - Sets `is_online = false` in DB and `ZREM riders:geo riderId` in Redis.

---

## 5. Exact API & Test-Hook Contract

### Consistent Error Format
```json
{
  "error": {
    "code": "INVALID_STATE_TRANSITION",
    "message": "Cannot transition order from PLACED to PICKED_UP",
    "details": {},
    "timestamp": "2026-12-23T16:30:00Z",
    "path": "/api/orders/123/status"
  }
}
```

### Required Endpoints
| Method & Path | Auth | Request / Headers | Response |
|---|---|---|---|
| `POST /api/auth/login` | Public | `{email, password}` | `{token, role, userId}` |
| `POST /api/orders` | `CUSTOMER` | Header `Idempotency-Key`, body `{restaurantId, items, dropoffLat, dropoffLng, total?}` | `201` (or `200` on replay) `{id, status, total, ...}` |
| `GET /api/orders/:id` | `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN` | — | `{id, status, total, paymentStatus, assignedRiderId, etaSeconds, ...}` |
| `POST /api/orders/:id/status` | `RESTAURANT`, `RIDER`, `CUSTOMER`, `ADMIN` | `{status, reason?}` | `{id, status, total, ...}` |
| `GET /api/orders/:id/track` | `CUSTOMER`, `ADMIN`, `RESTAURANT` | SSE (`text/event-stream`) | Events: `order_status`, `rider_location`, `eta_update` |
| `POST /api/riders/:id/location` | `RIDER`, `ADMIN` | `{lat, lng}` | `200 {online: true, lastSeenAt}` |
| `GET /api/riders/:id/offers` | `RIDER`, `ADMIN` | — | `{"offers": [{"offer_id": "...", "order_id": "...", "expires_at": "..."}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | `RIDER`, `ADMIN` | — | `200 {offerId, orderId, status: "ACCEPTED"}` |
| `POST /api/payments/webhook` | Public (HMAC) | Header `X-Signature: t=<unix>,v1=<hex>`, body `{id, type, data: {order_id, amount}}` | `200 {received: true}` |
| `POST /api/support/ask` | `CUSTOMER`, `ADMIN` | `{orderId, question}` | `{answer, delayReason, groundedData}` |
| `POST /api/eval/actors` | Public when `APP_EVAL_ENABLED=true` | `{riders, restaurants, customers, near: {lat, lng}, rider_capacity}` | `{riders: [{id, token, capacity}], restaurants: [{id, token}], customers: [{id, token}]}` |
| `GET /docs` | Public | — | Swagger UI (OpenAPI 3.0) |

---

## 6. SSE Tracking & Dynamic ETA

- **SSE Events on `GET /api/orders/:id/track`:**
  - `event: order_status` -> `{"orderId", "status", "assignedRiderId", "timestamp"}`
  - `event: rider_location` -> `{"orderId", "riderId", "lat", "lng", "timestamp"}`
  - `event: eta_update` -> `{"orderId", "etaSeconds", "distanceMeters", "phase": "TO_RESTAURANT|TO_CUSTOMER"}`
- **ETA Formula:**
  - If `status == READY` (rider heading to restaurant): `dist(rider, restaurant) + dist(restaurant, customer)`
  - If `status == PICKED_UP` (rider heading to customer): `dist(rider, customer)`
  - `roadDistanceMeters = haversineMeters * 1.35` (urban road factor)
  - `etaSeconds = round(roadDistanceMeters / (riderAvgSpeedKmh * 1000 / 3600)) + prepBufferSeconds`

---

## 7. Grounded AI Support (`POST /api/support/ask`)

- Uses **Gemini API** (`gemini-2.5-flash`) with **Function Calling**.
- System instruction strictly forbids inventing order statuses or locations; every claim must come from tool outputs:
  1. `get_order_snapshot(orderId)` — returns real DB `status`, `paymentStatus`, timestamps, `assignedRiderId`.
  2. `get_rider_live_location(orderId)` — returns current Redis/DB rider coords & live ETA.
  3. `get_dispatch_timeline(orderId)` — returns `order_events` & `dispatch_offers` attempts/timeouts.
- **Ops Delay Classification:** Deterministic + LLM-assisted classification stored in `orders.delay_reason`:
  - `PAYMENT_PENDING`, `KITCHEN_DELAY`, `NO_RIDER_AVAILABLE`, `OFFER_TIMEOUT_RETRY`, `SLOW_TRANSIT`, `ON_TIME`.

---

## 8. Bonus Features (30 pts)
1. **Route Batching (2 orders):** Riders with `active_orders == 1 < capacity` can be offered a second `READY` order if pickup & dropoff are within 1.5 km of their current route.
2. **Surge-Aware Assignment:** Redis tracks active `READY` orders vs online riders per `zone_id`. High demand/supply ratio increases `surge_multiplier` and prioritizes those orders in dispatch.
3. **Redis Rate Limiting:** Spring `OncePerRequestFilter` using Redis atomic `INCR` + `EXPIRE` per IP/User (e.g., 100 req/min general, 30 req/s for rider location pings), returning `429 Too Many Requests` with `Retry-After`.

---

## 9. Frontend Dashboards (React + TypeScript)
Four role-based views sharing a clean Tailwind + shadcn-style UI + Leaflet map:
1. **Customer Dashboard:** Place order, trigger mock signed payment, live Leaflet map with rider marker, SSE timeline, dynamic ETA, AI Support chat widget.
2. **Restaurant Dashboard:** Incoming orders list, accept/reject, mark `READY` to trigger async dispatch.
3. **Rider Dashboard:** Toggle/simulate GPS movement, live 30s countdown offer cards, Accept button, Mark `PICKED_UP` / `DELIVERED`.
4. **Admin / Ops Dashboard:** Live metrics (online riders, active orders, avg dispatch latency, delayed orders breakdown, rider capacity utilization, surge zones).

---

## 10. Testing & Deployment Strategy
- **Unit & Concurrency Integration Tests:** JUnit 5 + **Testcontainers** (PostgreSQL + Redis) testing:
  - Parallel dispatch race (10 threads trying to accept the same offer / same order -> exactly 1 succeeds).
  - Capacity guard (rider with `capacity=2` cannot accept 3rd order).
  - Late acceptance after 30s timeout -> rejected & reassigned.
  - Webhook HMAC verification & replay rejection.
- **Load Testing / Simulator:** `scripts/simulate.mjs` spawning 100 moving riders (5s pings) and 300 orders in 2 minutes, asserting zero double assignments and zero capacity violations (verified live on Railway in `57.7s`).
- **Deployment:**
  - Backend: Dockerized Spring Boot on **Railway** (with managed PostgreSQL + Redis).
  - Frontend: **Vercel** pointing to Railway API URL via `vercel.json` rewrites.

---

## 11. Architectural Trade-Offs & Walkthrough Notes

1. **Preventing Double Assignment & Capacity Violations**
   - **Application-level locking:** `DispatchService.dispatchOrder` and `acceptOffer` acquire PostgreSQL `SELECT ... FOR UPDATE` locks in deterministic order (`dispatch_offers` → `orders` → `riders`), preventing deadlocks and race conditions across threads.
   - **Pending-offer capacity reservation:** During dispatch, `activeOrders + count(PENDING offers)` is checked against `rider.capacity` under a rider row lock so burst orders don't pile onto one rider.
   - **Database-level safety net:** Even if a bug or external writer bypassed application locks, `uq_one_pending_offer_per_order`, `uq_one_accepted_offer_per_order`, and `CHECK (active_orders >= 0 AND active_orders <= capacity)` make double assignment and capacity overflow physically impossible in PostgreSQL.
   - *Trade-off:* Pessimistic locking serializes contention on the same order/rider row (acceptable because each order/rider is a tiny unit of contention), avoiding optimistic-lock retry storms under 300-order bursts.

2. **Late Offer Acceptance After 30-Second Timeout**
   - Two-layer guard: `OfferExpiryScheduler` sweeps `offer:expirations` ZSET every 1s (and DB `PENDING` rows past `expires_at` every 5s as Redis-restart fallback), committing `EXPIRED` inside `TransactionTemplate` *before* re-enqueuing to `dispatch:orders`.
   - If a rider clicks **Accept** at `t = 30.1s` before the sweeper runs, `acceptOffer` checks `Instant.now().isAfter(offer.getExpiresAt())`, marks it `EXPIRED`, and returns `409 Conflict (OFFER_EXPIRED)`.

3. **Scaling High-Frequency Location Writes (5s Pings)**
   - Location pings write coordinates and 60s TTL heartbeats to **Redis GEO** (`O(log N)`) and **Redis Hash/String** (`O(1)`), keeping nearest-rider radius queries sub-millisecond without hitting PostgreSQL geospatial indexes on every ping.
   - *Next scaling step:* Decouple the DB `riders.current_lat/lng` update into a periodic/async batch flush and partition `dispatch:orders` Redis Streams by `zone_id` for multi-city horizontal scaling.
