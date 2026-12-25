# Tomato Live

Food-delivery order dispatch and rider-tracking backend built with Java 25 and Spring Boot. PostgreSQL stores durable business data, RabbitMQ queues dispatch work, Redis GEO supports nearby-rider queries, and Server-Sent Events (SSE) stream tracking updates.

See [ARCHITECTURE.md](./ARCHITECTURE.md) for the architecture diagram, logical data model, and trade-offs.

## Setup

### Docker Compose

Prerequisites: Docker Desktop with Docker Compose.

On Windows PowerShell:

```powershell
Copy-Item .env.example .env
docker compose up --build -d
docker compose ps
```

On macOS/Linux, copy `.env.example` to `.env` and run the same `docker compose` commands.

| Service | Default address |
|---|---|
| API | http://localhost:8080 |
| Swagger UI | http://localhost:8080/docs |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| PostgreSQL | localhost:5432 |
| Redis | localhost:6379 |
| RabbitMQ | localhost:5672 |
| RabbitMQ management UI | http://localhost:15672 |

Change the corresponding host port in `.env` if one is already in use. The API container still listens on port 8080. Stop the local stack with `docker compose down`.

`.env` is local configuration and must not be committed. Values in `.env.example` are development/test values only; replace the JWT, database, and RabbitMQ credentials and disable the evaluation endpoint before deploying.

### Build and test

The project targets Java 25:

```powershell
# Windows
.\mvnw.cmd clean verify
```

```bash
# macOS/Linux
./mvnw clean verify
```

The automated tests use H2 and in-memory dispatch/location stores. They do not require Docker, Redis, or RabbitMQ.

## Test logins

No fixed application users or passwords are committed. Register a local customer, then use those credentials at the login endpoint:

```bash
curl -s http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"fullName":"Test Customer","email":"customer@example.test","password":"Local-Test-Password-21!","role":"CUSTOMER"}'

curl -s http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@example.test","password":"Local-Test-Password-21!"}'
```

For automated customer, restaurant, and rider identities, set `EVAL_ENABLED=true` and request disposable actors:

```bash
curl -s http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```

The response contains the test IDs and JWT tokens; use each as `Authorization: Bearer <token>`. These generated actors do not have fixed email/password login credentials. Public registration cannot create `ADMIN` accounts; this repository does not include an admin bootstrap login.

## Environment configuration

`.env.example` documents the variables used by Compose and Spring:

| Variable | Purpose |
|---|---|
| `APP_PORT`, `POSTGRES_PORT`, `REDIS_PORT`, `RABBITMQ_PORT`, `RABBITMQ_MANAGEMENT_PORT` | Host ports |
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | Local PostgreSQL |
| `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` | Local RabbitMQ and application connection |
| `JWT_SECRET`, `JWT_EXPIRATION_MS` | HS512 JWT signing and lifetime |
| `EVAL_ENABLED` | Enables `POST /api/eval/actors`; local example enables it |
| `PAYMENT_WEBHOOK_SECRET`, `PAYMENT_SIGNATURE_TOLERANCE_SECONDS` | Webhook signing key and timestamp window |
| `DISPATCH_QUEUE_MODE`, `DISPATCH_*` | RabbitMQ/in-memory queue, offer timeout, radius, batching, worker concurrency |
| `LOCATION_STORE_MODE`, `RIDER_OFFLINE_TIMEOUT_SECONDS`, `LOCATION_DB_SYNC_INTERVAL_SECONDS` | Redis/memory location store, offline window, database sync interval |
| `RATE_LIMIT_ENABLED`, `RATE_LIMIT_RPM`, `RATE_LIMIT_LOCATION_RPM` | API and location-ping rate limits |
| `OPENAI_API_KEY`, `OPENAI_MODEL` | Optional support-answer synthesis; blank key uses deterministic tool-grounded responses |
| `JPA_DDL_AUTO`, `JPA_SHOW_SQL` | Local Hibernate schema and SQL logging settings |

For the supplied webhook test contract, `.env.example` uses `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`. Webhook signatures are HMAC-SHA256 over `<unix-seconds>.<exact-raw-body>` and sent as `X-Signature: t=<unix-seconds>,v1=<hex-signature>`.

## API contract

| Method and path | Purpose |
|---|---|
| `POST /api/auth/register`, `POST /api/auth/login` | Register supported roles or obtain a JWT |
| `POST /api/orders` | Create an order; accepts `Idempotency-Key` and returns the original order on replay |
| `GET /api/orders`, `GET /api/orders/:id` | List visible orders or retrieve one (`id`, `status`, `total`, etc.) |
| `GET /api/orders/:id/events` | Read the chronological order event log |
| `POST /api/orders/:id/status` | Apply an authorized legal state transition |
| `POST /api/restaurants/:id/dishes/image` | Upload a sanitized JPEG/PNG image and save it in PostgreSQL |
| `GET /api/dishes/images/:imageId` | Read a public dish image by its stable ID |
| `POST /api/riders/:id/location` | Ingest rider location (`lat`/`lng` or `latitude`/`longitude`) |
| `GET /api/riders/:id/offers` | Return pending offers with `offer_id` and `order_id` |
| `POST /api/riders/:id/offers/:offerId/accept` | Atomically accept and assign an offer |
| `POST /api/riders/:id/offers/:offerId/reject` | Reject an offer and enqueue the next attempt |
| `GET /api/riders/nearby` | Find nearby online riders |
| `GET /api/orders/:id/track` | Subscribe to tracking events over SSE |
| `POST /api/payments/webhook` | Verify and process a signed payment event |
| `POST /api/support/ask`, `GET /api/support/delays` | Grounded order support and admin delay breakdown |
| `GET /api/admin/metrics` | Admin dispatch, rider-location, and tracking metrics |
| `POST /api/eval/actors` | Create disposable test identities when enabled |
| `GET /docs` | Swagger UI; OpenAPI is also at `/v3/api-docs` and `/openapi.json` |

Order states are `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, with cancellation permitted only from allowed states and roles. An order cannot be accepted before its payment status is `PAID`.

The SSE stream sends an initial `snapshot`, then `payment`, `status`, `rider_assigned`, and `location` events as data changes. Browser `EventSource` clients may use `?token=<JWT>`; use an Authorization header where available.

## Feature status

| Area | Status |
|---|---|
| JWT auth, role checks, validation, consistent error shape | Implemented; public registration rejects `ADMIN` |
| Order lifecycle and idempotent order creation | Implemented; API integration tests cover transitions and duplicate keys |
| Redis GEO rider lookup and 60-second offline detection | Implemented; automated tests exercise the in-memory location store |
| Asynchronous dispatch and race-safe assignment/capacity | Implemented; integration tests cover parallel dispatch and acceptance races |
| SSE tracking and ETA updates | Implemented; integration tests cover snapshot and live location events |
| Signed and replay-window-checked payment webhook | Implemented; integration tests cover forged, stale, and duplicate events |
| Tool-grounded support and delay classification | Implemented; test profile uses deterministic fallback (no external AI key) |
| Order batching, surge-aware assignment, rate limiting | Implemented |
| Dish image uploads | Sanitized JPEG/PNG bytes are stored in PostgreSQL so they survive web-service restarts; re-upload any older images that were stored on an ephemeral filesystem. |
| 200-order / 100-moving-rider simulator | Available in `LoadSimulator`; see command below. A live benchmark is not implied by the automated tests. |

The tests use H2, the in-memory queue, and the in-memory location store. They do not establish production PostgreSQL/Redis/RabbitMQ performance or prove the 50,000-orders/day target.

## Load simulator

Run against a started deployment. Default profile is 200 orders and 100 riders:

```bash
java src/main/java/com/tomato/simulator/LoadSimulator.java \
  --base-url http://localhost:8080 --orders 200 --riders 100
```

The 300-orders-in-two-minutes profile is:

```bash
java src/main/java/com/tomato/simulator/LoadSimulator.java \
  --base-url http://localhost:8080 --orders 300 --riders 100 --duration 120
```

## AI usage log

| Date | Development assistance | Runtime AI |
|---|---|---|
| 2026-12-24 | AI assistance used to review the existing project and draft/update these setup and architecture documents. | Support can call the OpenAI API only when `OPENAI_API_KEY` is configured. The test profile leaves it blank and uses deterministic tool-grounded synthesis; no OpenAI API calls are needed for tests. |
