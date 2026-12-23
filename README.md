# Tomato Live — Order Dispatch & Live Tracking Backend

Production-oriented food delivery order dispatch, high-frequency rider location ingestion, and real-time SSE tracking system built with **Java 21**, **Spring Boot 3**, **PostgreSQL 16**, **Redis 7**, **Gemini AI**, and **React + TypeScript**.

See [ARCHITECTURE.md](./ARCHITECTURE.md) for the full system design, PostgreSQL schema, concurrency model, and API contracts.

## Quick Local Setup

1. Copy `.env.example` to `.env` (set `GEMINI_API_KEY` if testing live Gemini function calling; deterministic DB-grounded fallback works even without a key).
2. Start PostgreSQL 16 and Redis 7:
   ```bash
   docker compose up -d
   ```
3. Run the backend (from `backend/`):
   ```bash
   mvn spring-boot:run
   ```
   OpenAPI / Swagger UI is served at `http://localhost:8080/docs`.
4. Run the frontend (from `frontend/`):
   ```bash
   npm install
   npm run dev
   ```
5. Run the 100-rider / 300-order simulator:
   ```bash
   node scripts/simulate.mjs
   ```

## Feature Status
- [x] **M1**: JWT Auth & Roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), validation, consistent `ApiError` format, Swagger OpenAPI at `/docs`
- [x] **M2**: Strict Order State Machine (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` + `CANCELLED`) & `Idempotency-Key` order creation
- [x] **M3**: High-frequency Rider Location ingestion (`Redis GEO`), 60s heartbeat & automated offline sweeper
- [x] **M4**: Async Queue-Driven Dispatch (`Redis Streams`), pessimistic locking (`SELECT FOR UPDATE`), partial unique DB indexes, 30s offer timeout & automatic reassignment
- [x] **M5**: Real-time SSE Tracking (`GET /api/orders/:id/track`) via Redis Pub/Sub & dynamic Haversine + EWMA speed ETA
- [x] **M6**: Signed Payment Webhook (`X-Signature` HMAC-SHA256 with `whsec_aiopen_r2_test`), replay window check & idempotent event table
- [x] **M7**: Grounded AI Support (`POST /api/support/ask`) using Gemini function calling + Ops delay classification
- [x] **Bonus**: 2-Order Route Batching, Surge-Aware Multiplier, Redis Rate Limiting
- [x] **G1 & G2**: JUnit 5 + Testcontainers concurrency race test & 100-rider / 300-order Node simulator
- [x] **Frontend**: Customer, Restaurant, Rider & Admin dashboards with live Leaflet map & 1-click Demo Actor bootstrap

## Test Logins / Demo Actors & Evaluation Access
- **Live Operations (Customer / Restaurant / Rider)**: Click **"Initialize Live Sandbox"** in the UI (calls `POST /api/eval/actors` when `APP_EVAL_ENABLED=true`).
- **Admin Telemetry**:
  - **Read-Only Demo Dashboard**: Click **"Open Demo Dashboard"** in the Admin Telemetry tab (reads `/api/eval/metrics` and `/api/eval/riders`).
  - **Protected Admin Endpoints (`/api/admin/**`)**: Requires an `ADMIN` JWT via `POST /api/auth/login` (seeded from `ADMIN_EMAIL` / `ADMIN_PASSWORD` env vars; never committed to the repo).
- **Single Live URL (`/api/*` + `/docs` + Frontend)**: Update `YOUR_RAILWAY_BACKEND_URL` in [frontend/vercel.json](./frontend/vercel.json) before deploying to Vercel so your single Vercel URL serves the UI, `/docs`, and `/api/*` endpoints.

## Live Load Benchmark (Verified on Railway)
- **Workload**: 100 moving riders (capacity = 2, 5s GPS pings) + 300 concurrent orders
- **Result**: `assigned=300/300`, `delivered=300/300`, `doubleAssignments=0`, `capacityViolations=0`
- **Total Execution Time**: `57.7s` (target: `<= 120s`)

## AI Usage Log
- Architecture, Spring Boot 3 modular monolith, Testcontainers race tests, and React/Leaflet dashboards implemented with Antigravity AI.
