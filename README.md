# Tomato Live — Real-Time Order Dispatch & Tracking Backend

High-concurrency food delivery backend built with **Java 21**, **Spring Boot**, **PostgreSQL**, **Redis GEO**, **RabbitMQ**, **Server-Sent Events (SSE)**, and **grounded AI support**.

## Architecture

```
                     ┌──────────────────────────┐
   Clients / Tests ──►│   Spring Security + JWT  │◄── RateLimitFilter (429)
                     └────────────┬─────────────┘
                                  │
        ┌─────────────────────────┼───────────────────────────┐
        ▼                         ▼                           ▼
┌───────────────┐       ┌──────────────────┐        ┌──────────────────┐
│   Order API   │       │  Payment Webhook │        │  Rider Location  │
│ (Idempotent + │       │  (HMAC-SHA256 +  │        │   (5s GPS pings) │
│ State Machine)│       │  replay + dedup) │        │                  │
└───────┬───────┘       └──────────────────┘        └────────┬─────────┘
        │ afterCommit()                                      │
        ▼                                                    ▼
┌────────────────┐                                 ┌───────────────────┐
│ RabbitMQ Queue │ (fallback: inmemory async pool) │ Redis GEO + ZSET  │
│  + DLQ + Retry │                                 │  (L1 grid cache,  │
└───────┬────────┘                                 │  60s offline TTL) │
        ▼                                          └────────┬──────────┘
┌────────────────────┐                                      │
│ Dispatch Worker    │◄──── nearest riders / surge / batch ─┘
│ (Pessimistic locks │
│  + atomic UPDATEs) │
└───────┬────────────┘
        ▼
┌────────────────────┐      ┌────────────────────────────────────────┐
│   SSE Tracking     │─────►│ GET /api/orders/:id/track              │
│  + Live EtaService │      │ events: snapshot, status, payment,     │
└────────────────────┘      │         rider_assigned, location       │
                            └────────────────────────────────────────┘
```

## Quick Start (Docker Compose)

```bash
docker compose up --build
```

Services started:
- **App**: `http://localhost:8080`
- **OpenAPI / Swagger UI**: `http://localhost:8080/docs` (raw spec: `/v3/api-docs` and `/openapi.json`)
- **PostgreSQL**: `localhost:5432`
- **Redis**: `localhost:6379`
- **RabbitMQ**: `localhost:5672` (management UI: `http://localhost:15672`)

### Key Environment Variables

| Variable | Default | Description |
|---|---|---|
| `PORT` | `8080` | HTTP server port |
| `JWT_SECRET` | dev fallback (≥64 bytes) | HS512 JWT signing secret |
| `EVAL_ENABLED` | `false` (`true` in compose) | Enables `POST /api/eval/actors` |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC-SHA256 secret for `POST /api/payments/webhook` |
| `PAYMENT_SIGNATURE_TOLERANCE_SECONDS` | `300` | Replay window (±seconds) for webhook `t=` |
| `DISPATCH_QUEUE_MODE` | `rabbitmq` | `rabbitmq` or `inmemory` (async worker pool) |
| `DISPATCH_OFFER_TIMEOUT_SECONDS` | `30` | Offer acceptance timeout before re-dispatch |
| `LOCATION_STORE_MODE` | `redis` | `redis` (Redis GEO + ZSET) or `memory` |
| `RIDER_OFFLINE_TIMEOUT_SECONDS` | `60` | Silence threshold to mark rider offline |
| `RATE_LIMIT_ENABLED` | `true` | Enables sliding/fixed-window rate limiting |
| `OPENAI_API_KEY` | *(empty)* | Optional; falls back to deterministic grounded tool synthesizer |

## API Contract

### Core Endpoints
- `POST /api/auth/register` — Register `CUSTOMER`, `RESTAURANT`, or `RIDER` (returns JWT + `riderId`/`restaurantId`)
- `POST /api/auth/login` — Authenticate and receive JWT
- `POST /api/orders` — Create order (supports `Idempotency-Key` header; replay returns HTTP `200` with `Idempotent-Replayed: true`)
- `GET /api/orders` — List orders scoped to caller role
- `GET /api/orders/:id` — Get order JSON (includes `id`, `status`, `total`, `paymentStatus`, `riderId`, `surgeMultiplier`)
- `GET /api/orders/:id/events` — Chronological audit log of order events
- `POST /api/orders/:id/status` — Legal state transitions:
  - `PLACED → ACCEPTED` (requires `paymentStatus == PAID`; `RESTAURANT`/`ADMIN`)
  - `PLACED → CANCELLED` (`CUSTOMER`/`RESTAURANT`/`ADMIN`)
  - `ACCEPTED → READY` (`RESTAURANT`/`ADMIN` — enqueues async dispatch after commit)
  - `ACCEPTED → CANCELLED` (`CUSTOMER`/`RESTAURANT`/`ADMIN`)
  - `READY → PICKED_UP` (assigned `RIDER`/`ADMIN`)
  - `READY → CANCELLED` (`ADMIN`)
  - `PICKED_UP → DELIVERED` (assigned `RIDER`/`ADMIN`; releases rider capacity)
- `POST /api/riders/:id/location` — High-frequency GPS ping (accepts `{lat, lng}` or `{latitude, longitude}`)
- `GET /api/riders/:id/offers` — Returns `{"offers": [{"offer_id", "order_id", ...}]}`
- `POST /api/riders/:id/offers/:offerId/accept` — Atomically accepts offer and assigns rider
- `POST /api/riders/:id/offers/:offerId/reject` — Rejects offer and immediately dispatches next nearest rider
- `GET /api/riders/nearby?lat=...&lng=...&radiusKm=5` — Nearest online available riders
- `GET /api/orders/:id/track` — Real-time **SSE** tracking stream (`Authorization: Bearer ...` or `?token=...`)
- `POST /api/payments/webhook` — Signed webhook (`X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<rawBody>")>`)
- `POST /api/support/ask` — Grounded AI support answering from live tool calls (`getOrderDetails`, `getOrderTimeline`, `getRiderLocationAndEta`, `getDispatchStatus`, `classifyDelayReason`)
- `GET /api/support/delays` — Ops delay-reason breakdown (`ADMIN`)
- `GET /api/admin/metrics` — Live surge, queue backend, geo backend, SSE subscribers (`ADMIN`)
- `POST /api/eval/actors` — Test hook gated by `EVAL_ENABLED=true`
- `GET /docs` — OpenAPI 3.1 Swagger UI (`/v3/api-docs`, `/openapi.json`)

### Consistent Error Format
All errors (validation, auth, forbidden, not found, illegal transitions, expired offers, rate limits) return:
```json
{
  "error": { "code": "INVALID_STATE_TRANSITION", "message": "..." },
  "status": 409,
  "message": "...",
  "timestamp": "2026-12-23T16:00:00Z"
}
```

### SSE Tracking Channel (`GET /api/orders/:id/track`)
Connect with `Authorization: Bearer <token>` or `?token=<token>` (for browser `EventSource`). Events emitted:
- `snapshot` — Sent immediately upon connect with current status, rider location, distance, ETA (`eta_minutes`, `eta_seconds`, `leg`)
- `payment` — Payment status updates
- `status` — Order status transitions
- `rider_assigned` — Rider assignment notifications
- `location` — Live updates on every 5-second ping from the assigned rider with recalculated ETA

## Walkthrough Design Notes

1. **How double assignment and capacity overflow are prevented:**
   - Every dispatch selection (`dispatchNextRider`) acquires a `PESSIMISTIC_WRITE` row lock on `orders` so parallel queue workers cannot create overlapping active offers.
   - Every offer acceptance (`acceptOffer`) acquires locks in a strict global order (`Order → Rider → DispatchOffer`) to prevent deadlocks, then executes three conditional atomic SQL updates:
     - `UPDATE orders SET rider_id = :r WHERE id = :o AND rider_id IS NULL AND status = 'READY'`
     - `UPDATE riders SET active_order_count = active_order_count + 1, available = ... WHERE id = :r AND active_order_count < capacity`
     - `UPDATE dispatch_offers SET status = 'ACCEPTED' WHERE id = :offer AND status = 'PENDING'`
   - Any competing pending offers for that order are marked `SUPERSEDED`. Optimistic `@Version` columns provide defense-in-depth.

2. **What happens when a rider accepts after the 30-second timeout:**
   - `acceptOffer` runs inside a single `TransactionTemplate` returning a typed outcome (`ok` / `fail` / `reEnqueueOrderId`), ensuring unexpected errors always roll back completely while `EXPIRED` and `SUPERSEDED` offer updates commit cleanly with zero self-deadlock.
   - When `now >= offer.expiresAt`, it persists `status = EXPIRED` and `respondedAt`, writes an `OFFER_EXPIRED` audit event, commits, then asynchronously enqueues re-dispatch to the next nearest rider and returns HTTP `409 Conflict` with error code `OFFER_EXPIRED`.
   - In addition, a background sweeper runs every 2 seconds to expire ignored offers and re-enqueue unassigned `READY` orders.

3. **How location writes scale:**
   - 5-second pings write directly to **Redis GEO** (`GEOADD` + heartbeat `ZADD`) and an L1 in-memory spatial grid index (`CELL_DEGREES = 0.05`).
   - Nearest-rider lookups use Redis `GEOSEARCH` (`O(log N + M)`) without scanning PostgreSQL.
   - PostgreSQL `riders` row writes are throttled (`LOCATION_DB_SYNC_INTERVAL_SECONDS`, default `30s`) while first pings and offline transitions persist immediately.
   - Riders silent for >60 seconds are evicted via `ZRANGEBYSCORE` and marked offline automatically.

## Bonus Features Included
- **Order Batching**: Riders with `capacity >= 2` holding 1 active order remain eligible for a second nearby order on the same route (same restaurant or within `DISPATCH_BATCH_DETOUR_KM`).
- **Surge-Aware Dispatch**: Live surge multiplier based on unassigned `READY` orders vs. free online riders dynamically expands search radius and adjusts ETA.
- **Rate Limiting**: Per-client fixed-window limiter with `X-RateLimit-*` headers and `429 RATE_LIMITED`, using a separate high-throughput quota for 5s rider location pings.

## Running Tests & Simulator

```bash
# Run unit + integration tests (including dispatch race & capacity concurrency tests)
mvn test

# Run the pure Java simulator (200 orders, 100 moving riders; zero external deps)
java src/main/java/com/tomato/simulator/LoadSimulator.java --base-url http://localhost:8080 --orders 200 --riders 100

# Evaluation benchmark profile (300 orders in 2 minutes, 100 riders)
java src/main/java/com/tomato/simulator/LoadSimulator.java --base-url http://localhost:8080 --orders 300 --riders 100 --duration 120
```
