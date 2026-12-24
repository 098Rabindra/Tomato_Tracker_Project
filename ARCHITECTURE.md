# Architecture

## Component diagram

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider clients]
    SEC[Spring Security and JWT]
    API[Spring MVC API]
    ORD[Order service and state machine]
    DB[(PostgreSQL)]
    Q[(RabbitMQ dispatch queue)]
    W[Dispatch consumer / worker]
    GEO[(Redis GEO and heartbeat ZSET)]
    LOC[Rider location service]
    SSE[SSE tracking gateway]
    PAY[Signed payment webhook]
    SUP[Support tools and optional LLM]

    C --> SEC --> API
    API --> ORD
    ORD <--> DB
    ORD -->|after transaction commit| Q
    Q --> W
    W --> ORD
    W --> GEO
    API --> LOC
    LOC --> GEO
    LOC --> DB
    LOC --> SSE
    ORD --> SSE
    C <-->|snapshot and live events| SSE
    C --> PAY --> DB
    API --> SUP
    SUP --> ORD
    SUP --> LOC
```

## Request and dispatch flow

1. A customer creates an order through `POST /api/orders`. `Idempotency-Key` is optional and unique per customer when supplied; a replay returns the previously created order.
2. Payment events enter through `POST /api/payments/webhook`. The service validates HMAC-SHA256 over the exact raw body and checks timestamp freshness before applying the event once.
3. Restaurant status transitions are validated and persisted in a transaction. On `READY`, a dispatch request is enqueued only after commit; the HTTP request does not perform rider selection.
4. The RabbitMQ consumer invokes dispatch. It selects nearby eligible riders and creates a 30-second offer. Rider acceptance locks the order, rider, and offer, then uses conditional updates so competing requests cannot double-assign an order or exceed capacity.
5. Rider pings update the hot location store. Status, payment, rider assignment, and location changes are sent to active SSE subscribers with current ETA data.

The `inmemory` dispatch queue is an asynchronous local/test alternative. It is process-local and non-durable; RabbitMQ is the deployment queue.

## Data model

The database entities use scalar identifier columns rather than JPA relationship mappings. Diagram links below are logical references; no ORM foreign-key relations are declared.

```mermaid
erDiagram
    APP_USER {
        bigint id PK
        string full_name
        string email UK
        string password
        string role
        boolean enabled
    }
    RESTAURANT {
        bigint id PK
        bigint user_id
        string name
        double latitude
        double longitude
        int avg_prep_minutes
    }
    RIDER {
        bigint id PK
        bigint user_id
        string phone UK
        boolean available
        boolean online
        int capacity
        int active_order_count
        double latitude
        double longitude
    }
    FOOD_ORDER {
        bigint id PK
        bigint customer_id
        bigint restaurant_id
        bigint rider_id
        decimal total
        string status
        string payment_status
        string idempotency_key
        double surge_multiplier
    }
    DISPATCH_OFFER {
        bigint id PK
        bigint order_id
        bigint rider_id
        string status
        int attempt_number
        datetime expires_at
    }
    ORDER_EVENT {
        bigint id PK
        bigint order_id
        string event_type
        string from_status
        string to_status
        bigint actor_id
        datetime created_at
    }
    PAYMENT_EVENT {
        bigint id PK
        string event_id UK
        string event_type
        bigint order_id
        decimal amount
        datetime processed_at
    }

    APP_USER ||--o{ RESTAURANT : "logical user_id"
    APP_USER ||--o{ RIDER : "logical user_id"
    APP_USER ||--o{ FOOD_ORDER : "customer_id"
    RESTAURANT ||--o{ FOOD_ORDER : "restaurant_id"
    RIDER o|--o{ FOOD_ORDER : "rider_id"
    FOOD_ORDER ||--o{ DISPATCH_OFFER : "order_id"
    RIDER ||--o{ DISPATCH_OFFER : "rider_id"
    FOOD_ORDER ||--o{ ORDER_EVENT : "order_id"
    FOOD_ORDER ||--o{ PAYMENT_EVENT : "order_id"
```

Important indexes and constraints:

- Orders have a unique `(customer_id, idempotency_key)` constraint and indexes for status, customer, restaurant, and rider/status queries.
- Dispatch offers are indexed by order/status, rider/status, and status/expiry.
- Payment event IDs are unique to make duplicate webhook delivery idempotent.
- Order, rider, and offer entities have optimistic version fields; dispatch acceptance additionally uses pessimistic locks and conditional updates.
- Rider coordinates and heartbeat timestamps are also stored in Redis GEO and a sorted set for nearby and online queries.

## Trade-offs and limits

| Decision | Benefit | Cost / limit |
|---|---|---|
| PostgreSQL stores durable business state; Redis stores hot rider locations | Durable orders with efficient geospatial queries | Redis loss/failover may temporarily remove hot locations; the in-memory fallback is process-local |
| Location pings go to the hot store immediately; database row writes are throttled | Reduces frequent writes to the durable rider row | The database copy can lag the latest ping by the configured sync interval |
| RabbitMQ drives dispatch asynchronously after order commit | Keeps rider selection out of the status request and supports independent workers | Requires a broker in deployment; the in-memory alternative is not durable |
| Offer acceptance combines pessimistic locks, conditional updates, and optimistic versions | Defense in depth for concurrent assignment and rider capacity | More database coordination on the critical acceptance path |
| SSE is used for one-way tracking updates | Simple browser-compatible push stream | Clients reconnect to receive updates; SSE is not bidirectional |
| Rider and order references are scalar IDs, not mapped JPA relations | Keeps domain writes explicit | Referential integrity and cascades are not represented by ORM relationships |
| Optional OpenAI synthesis uses live tool results; deterministic synthesis is the no-key fallback | An API key is not required for local operation | Prompt grounding is not a formal guarantee against an external model inventing facts |
| H2 and in-memory queue/location are used for automated tests | Fast tests without external services | Does not prove PostgreSQL, Redis, or RabbitMQ production behavior or throughput |

## Validation scope

`mvnw clean verify` exercises API integration flows, payment signature/idempotency checks, SSE events, and dispatch concurrency against H2 and the in-memory queue/location implementations. The Java load simulator can exercise 200 orders and 100 moving riders (or 300 orders over 120 seconds) against a running deployment. A live benchmark is required to substantiate production-scale throughput.
