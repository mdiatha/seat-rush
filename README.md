# seat-rush

A ticketing backend for flash sales: thousands of buyers try to grab a few hundred
seats at the same moment, and no seat may ever be sold twice.

Built to learn and measure the scalability parts of backend engineering: concurrency control,
idempotent payments, queues, caching, admission control and load testing.

## Status

**All 6 milestones built.** Seat holds under contention, idempotent payments against an
unreliable provider, an outbox feeding RabbitMQ workers, a Redis waiting room and rate
limiter, load tests with Grafana dashboards and tracing, and a React demo UI.

| # | Milestone | Status |
|---|---|---|
| 1 | Seat holds + three concurrency-control strategies, benchmarked | Done |
| 2 | Orders, mock payment provider (failures, timeouts, duplicate webhooks), idempotency keys, outbox | Done |
| 3 | RabbitMQ workers for emails, receipts and refunds (acks, retries, dead-letter queues) | Done |
| 4 | Redis: waiting room (admission control), rate limiting, availability cache | Done |
| 5 | Load testing at scale + Grafana dashboards + tracing | Done (results: run `load/run-experiment.sh`) |
| 6 | React frontend: live seat map, waiting room, checkout, API log | Done |

## Architecture

```mermaid
flowchart LR
    buyer([Buyer / k6]) --> rl
    subgraph api[Spring Boot API]
        rl[Rate limiter] --> wr[Waiting room check]
        wr --> holds[Seat holds]
        holds --> checkout[Checkout + idempotency keys]
        relay[Outbox relay]
        workers[Notification + refund workers]
    end
    rl <-->|token buckets| redis[(Redis)]
    wr <-->|queue, passes| redis
    api -->|availability cache| redis
    holds -->|conditional UPDATE| pg[(PostgreSQL<br/>source of truth)]
    checkout -->|order + outbox row,<br/>one transaction| pg
    checkout <-->|charge, idempotency key| provider[Payment provider<br/>mock, unreliable]
    provider -.->|webhooks, may repeat| api
    relay -->|poll outbox| pg
    relay -->|publisher confirms| mq[[RabbitMQ]]
    mq --> workers
    mq -.->|after 3 failures| dlq[[Dead-letter queues]]
    workers --> pg
    api -.->|metrics| prom[Prometheus] --> grafana[Grafana]
    api -.->|traces| jaeger[Jaeger]
```


| Component | Technology | Responsibility |
|---|---|---|
| API service | Java 21, Spring Boot 3.5 | Events, seats, holds, checkout |
| Database | PostgreSQL 16 | **Single source of truth** for seat inventory |
| Cache | Redis | Event availability (never decides who gets a seat) |
| Waiting room | Redis | Admission control and queueing |
| Rate limiter | Redis (Lua token bucket) | Per-client request limits shared across app instances |
| Background workers | Java, RabbitMQ | Payments, emails, receipts (fed by a transactional outbox) |
| Observability | Prometheus, Grafana | Latency, throughput, errors, pool saturation |

## Quick start

Needs Java 21, Maven and Docker Desktop. To check your setup and run all tests in one go:
`bash run-tests.sh` (writes everything to `build-log.txt`).

```bash
docker compose up -d            # Postgres, Redis, RabbitMQ, Prometheus, Grafana
mvn spring-boot:run             # API on http://localhost:8080 (Flyway creates the schema)
```

Try it:

```bash
# Create an event with 500 seats
curl -s -X POST localhost:8080/api/events -H 'Content-Type: application/json' -d '{
  "name": "Leafs vs Habs", "startsAt": "2027-02-01T00:00:00Z",
  "sections": [{"name": "101", "rows": 20, "seatsPerRow": 25}]}'

# List available seats
curl -s 'localhost:8080/api/events/1/seats?available=true&limit=5'

# Hold seat 1 (try strategy=pessimistic|optimistic|atomic)
curl -s -X POST 'localhost:8080/api/seats/1/hold?strategy=atomic' \
  -H 'Content-Type: application/json' -d '{"holderId": "user-42"}'

# Someone else tries the same seat -> 409
curl -s -X POST 'localhost:8080/api/seats/1/hold' \
  -H 'Content-Type: application/json' -d '{"holderId": "user-99"}'

# Release your hold early
curl -s -X DELETE 'localhost:8080/api/seats/1/hold?holderId=user-42'
```

## API

| Method | Path | Result |
|---|---|---|
| POST | `/api/events` | 201 + seat counts. Seats are generated per section (rows x seatsPerRow) |
| GET | `/api/events/{id}` | Seat counts: total, available, held, sold |
| GET | `/api/events/{id}/seats?available=true&limit=100` | Seat list (max 1,000) |
| POST | `/api/seats/{seatId}/hold?strategy=atomic` | 201 held, 409 taken, 404 no such seat, 503 overloaded |
| DELETE | `/api/seats/{seatId}/hold?holderId=...` | 204 released, 409 not your hold |
| GET | `/actuator/prometheus` | Metrics, incl. `seatrush_hold_seconds` by strategy and outcome |

A hold lasts 10 minutes (`seatrush.hold.ttl`). An expired hold counts as available
immediately, and a background sweeper resets expired holds every 5 seconds.
All expiry times come from the **database clock**, so multiple API instances can't disagree.

## Checkout and payments (milestone 2)

```bash
# Hold a seat first (see above), then pay for it. Generate ONE key per purchase
# and reuse it for every retry of that purchase.
curl -s -X POST localhost:8080/api/checkout \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: 6f1c2a9e-0d4b-4c55-9a3e-2b7f0e1d8c11' \
  -d '{"seatId": 1, "holderId": "user-42"}'

# Run the exact same command again: same response, plus "Idempotent-Replayed: true",
# and no second charge.

curl -s localhost:8080/api/orders/1     # poll after a 202
```

| Response | Meaning |
|---|---|
| 201 | Paid. Seat is SOLD to you |
| 202 | Payment outcome unknown (provider timed out). A webhook or reconciliation will settle it; poll the order |
| 402 | Card declined. You still hold the seat, so retry with a **new** key |
| 409 | No valid hold, another buyer is mid-payment, or the same key is still running |
| 422 | This key was already used for a different request |

### How it stays correct

```
POST /api/checkout
 1. claim Idempotency-Key          INSERT ... ON CONFLICT DO NOTHING: duplicates replay the stored response
 2. start order       [tx]         check + extend the hold, INSERT PENDING_PAYMENT order
 3. charge provider   (no tx)      provider key "order-<id>": retries can't charge twice
 4. apply result      [tx]         OrderFinalizer: order + seat + outbox event commit together
 5. store response on the key

Also settling orders, through the same idempotent OrderFinalizer:
 - POST /api/webhooks/payments     deduplicated by event id; stale events can't undo newer state
 - PaymentReconciler (every 10 s)  asks the provider about orders stuck in PENDING_PAYMENT
 - OutboxRelay (every 1 s)         publishes outbox events; FOR UPDATE SKIP LOCKED, at-least-once
```

| Failure | What happens |
|---|---|
| Client retries (double-click, flaky network) | Same Idempotency-Key replays the first response |
| Provider charges, then the response times out | Order stays PENDING (never marked failed); webhook or reconciliation confirms it |
| Webhook delivered twice | Second copy recognised by event id, ignored |
| Webhooks arrive out of order | A decline after a success is ignored; a success after a decline is still applied |
| Webhook lost entirely | Reconciliation finds the charge and confirms the order |
| Buyer's hold expires while payment is stuck, and the seat is re-held | A partial unique index blocks a second live order; if the old payment later succeeds, it's flagged REFUND_REQUIRED |
| App crashes after committing | Outbox rows are already in the database; the relay publishes them on restart |

The **mock payment provider** runs inside the app at `/mock-provider` and only ever talks
to the rest of the app over HTTP, like Stripe would. Its failure rates are set in
`application.yml` under `seatrush.mock-provider` (by default: 10% declines, 5% "charged
but timed out", 20% duplicate webhooks).

## Background workers (milestone 3)

```
OutboxRelay ──► seatrush.events (topic exchange, publisher confirms, persistent messages)
                  ├─ order.*               ──► seatrush.notifications ──► NotificationWorker  (emails + receipts)
                  └─ order.RefundRequired  ──► seatrush.refunds       ──► RefundWorker        (refund via provider)

a message that fails 3 attempts (0.5 s, 1 s backoff) ──► seatrush.dlx ──► seatrush.<queue>.dlq
```

| Guarantee | How |
|---|---|
| No event lost between the database and the broker | Transactional outbox + publisher confirms: a row is marked published only after RabbitMQ confirms it |
| Duplicates are harmless | Every message has a stable id (`outbox-<id>`); workers record it in `processed_messages` **in the same transaction** as their side effect |
| A failed attempt is retried, not skipped | If the work throws, the `processed_messages` row rolls back with it |
| Poison messages don't loop forever | After 3 attempts the message is rejected and dead-lettered, with an `x-death` header saying why |
| A refund is issued at most once | The provider call uses idempotency key `refund-order-<id>`, so a redelivery after a crash returns the original refund |

Flaky email is simulated with `seatrush.workers.email-failure-rate` (default 5%). Watch
retries and dead letters in the RabbitMQ UI at http://localhost:15672 (guest / guest).
To run the API without a broker, set `seatrush.outbox.publisher=log`.

## Waiting room, rate limiting and cache (milestone 4)

During a big sale, far more people arrive than Postgres can serve at once. Three Redis
layers sit in front of it:

```
buyer ──► rate limiter (token bucket per client) ──► 429 if over the limit
      ──► waiting room: join queue ──► admitted in FIFO batches, up to maxActive shoppers
      ──► hold a seat (needs X-Queue-Ticket with a valid pass) ──► Postgres decides
GET /api/events/{id} ──► Redis cache (2 s TTL) ──► Postgres only on a miss
```

```bash
# Operator: put a waiting room in front of event 1 (50 admitted per second, 500 shopping at once)
curl -s -X PUT localhost:8080/api/events/1/waiting-room -H 'Content-Type: application/json' \
  -d '{"admitPerTick": 50, "maxActive": 500, "passTtlSeconds": 600}'

# Buyer: join the line, then poll until state is ADMITTED
curl -s -X POST localhost:8080/api/events/1/queue -H 'Content-Type: application/json' -d '{"holderId": "user-42"}'
curl -s localhost:8080/api/events/1/queue/<ticket>

# Once admitted, hold a seat with the ticket
curl -s -X POST 'localhost:8080/api/seats/1/hold' -H 'Content-Type: application/json' \
  -H 'X-Queue-Ticket: <ticket>' -d '{"holderId": "user-42"}'
```

| Design decision | Why |
|---|---|
| Rate limiter and waiting room are Lua scripts | Each read-modify-write runs atomically in Redis: two requests can't both spend the last token, and two admitters can't both fill the last slot |
| Scripts use Redis's clock (`TIME`), not the app's | Every app instance agrees on time, the same reason holds use Postgres's `now()` |
| A pass stores the holder it was issued to | A leaked ticket can't be used by someone else |
| One admitter per tick, via a short lease (`SET NX PX`) | With 3 app instances, the admit rate doesn't silently triple |
| All of an event's keys share a `{eventId}` hash tag | They land on one Redis Cluster slot, so one script can touch them all |
| Rate limiter and cache fail **open**; waiting room fails **closed** (503) | Losing the rate limiter or cache briefly is harmless (Postgres still guarantees correctness). Admitting everyone because Redis is down would recreate the stampede |
| The cache is allowed to be stale | It only informs buyers. A stale "3 left" costs one 409; seat ownership is always decided by Postgres |

Rate limits are set under `seatrush.rate-limit` (default: bursts of 20, 5 requests/second
per `X-Client-Id`). Over the limit you get `429` with a `Retry-After` header.

## Frontend (milestone 6)

```bash
cd frontend && npm install && npm run dev     # http://localhost:5173 (the backend must be running)
```

Create an event in the box office, turn the waiting room on, and open the page in two
tabs to race yourself for the same seat. The "What the server said" panel lists every
request with its status code, so you can watch the backend's behaviour: `403` before
you're admitted, `409` when you lose a race, `429` when rate limited, `202` when the
payment provider times out, and an idempotent replay when you pay twice with the same key.

## Load testing, dashboards and tracing (milestone 5)

The experiment: run the **same flash sale twice**, once with the waiting room and once
without, and compare what Postgres goes through.

```bash
docker compose up -d                 # includes Grafana (dashboard preloaded) and Jaeger
mvn spring-boot:run                  # in another terminal

k6 run load/flash-sale.js                         # 1,000 buyers for 300 seats, waiting room ON
k6 run -e WAITING_ROOM=off load/flash-sale.js     # same buyers, everyone hits Postgres at once
```

Each k6 buyer joins the line, polls until admitted, holds a random seat (retrying if
someone beat them to it), pays, and leaves the line. Scale it up with `-e RATE=200
-e DURATION=60s -e SEATS=2000`.

**Where to look**
- Grafana, http://localhost:3000 → "Seat Rush": requests and p99 latency per endpoint, the
  waiting room draining, database pool in use vs threads waiting for a connection,
  503s and 429s, cache hit ratio, worker throughput.
- Jaeger, http://localhost:16686 → service `seat-rush`: one trace per request. Message
  sends to RabbitMQ and the worker that handles them carry the same trace id.

To run both sales and get the table below filled in automatically (also checks Postgres
for double-bookings): `bash load/run-experiment.sh`. Results are saved in `load/results/`.

**Results** (from `load/run-experiment.sh`)

At the default load (50 buyers/s for 20s, 300 seats), 300 seats isn't enough contention to
stress the database pool — both runs stay fast and no connections back up:

| Run | Purchases | p99 hold | p99 checkout | 503s | Max threads waiting for a DB connection | Double-bookings |
|---|---|---|---|---|---|---|
| Waiting room ON | 267 | 20 ms | 2029 ms | 0 | 0 | 0 |
| Waiting room OFF | 273 | 20 ms | 2009 ms | 0 | 0 | 0 |

Pushed harder (`RATE=800 DURATION=30s SEATS=200`, i.e. 800 buyers/s against 200 seats and a
20-connection pool), the waiting room's protection shows up clearly:

| Run | Purchases | p99 hold | p99 checkout | 503s | Max threads waiting for a DB connection | Double-bookings |
|---|---|---|---|---|---|---|
| Waiting room ON | 183 | 1524 ms | 2438 ms | 0 | 0 | 0 |
| Waiting room OFF | 167 | 767 ms | 2418 ms | 7 | 7 | 0 |

With the waiting room off, buyers hit Postgres directly and the connection pool backs up
(7 threads waiting, 7 requests 503'd). With it on, admission control keeps concurrent load
under the pool's capacity — zero threads ever wait for a connection — at the cost of buyers
spending up to ~59s p99 queueing before they're even let in. Zero double-bookings across
every run at every load tested.

**Bug found and fixed while running this experiment:** at 800 buyers/s (2,000+ concurrent
k6 VUs), some in-flight requests were cancelled before the server could finish handling
them, surfacing as `java.util.concurrent.CancellationException` → an unhandled 500 instead
of the app's intended 503 "overloaded" response. Added a handler for it in
`ApiExceptionHandler` so cancellation under extreme load reports as back-pressure, not a bug.

`hold-rush.js` (milestone 1) still compares the three locking strategies on their own.

## The three concurrency strategies

All three guarantee that one seat has at most one holder. They differ in *how*,
and that changes their speed under contention.

| Strategy | How it works | Expected strength | Expected weakness |
|---|---|---|---|
| `pessimistic` | `SELECT ... FOR UPDATE` locks the row, then check and update in a transaction | Simple to reason about | Buyers queue on the lock while holding pooled connections |
| `optimistic` | Read row + `version` without locking, then `UPDATE ... WHERE version = ?`; retry if 0 rows | No locks held between read and write | Wasted work and retries when many buyers want the same seat |
| `atomic` | One `UPDATE ... WHERE status = 'AVAILABLE' RETURNING ...` | One round trip, no read-then-write gap | Logic lives in SQL |

Why the atomic update is safe: under READ COMMITTED, if two UPDATEs hit the same row,
the second waits for the first to commit, then **re-evaluates its WHERE clause against
the new row**. The seat is no longer AVAILABLE, so it matches zero rows.

## Tests

```bash
mvn test
```

Tests run against a real Postgres 16 started by Testcontainers (Docker must be running).
An in-memory database would hide exactly the locking bugs being tested. To use an
existing Postgres instead: `TEST_DATABASE_URL=jdbc:postgresql://localhost:5433/seatrush
TEST_DATABASE_USER=seatrush TEST_DATABASE_PASSWORD=seatrush mvn test`.

For **each** strategy, `SeatHoldConcurrencyTest` checks:
- 300 buyers released at the same instant on 1 seat: exactly 1 wins, 299 get "unavailable",
  and the database agrees with the winner.
- 2,000 buyers across 100 seats: no seat is ever reported held to two buyers.
- An expired hold can be taken by someone else; unknown seats return NOT_FOUND.
- Only the holder can release a hold; the sweeper releases only expired holds.

`CheckoutIntegrationTest` runs checkout over real HTTP against the mock provider:
- 10 concurrent copies of one request with the same key: one order, one charge.
- Same key for a different request: 422.
- Declined card fails the order; a retry with a new key succeeds.
- Provider charges then times out: the order ends CONFIRMED with exactly one charge.
- Lost webhook: reconciliation confirms the order.
- Duplicate webhook applied once; a stale decline after a success is ignored.
- Payment succeeds after the seat was re-held by someone else: REFUND_REQUIRED.

`MessagingIntegrationTest` runs the outbox, a real RabbitMQ (Testcontainers) and the workers:
- A confirmed order produces exactly one email and one receipt.
- The same message delivered twice is recognised and skipped.
- A message that fails every attempt ends up in the dead-letter queue, with no side effects.
- A lost seat is refunded exactly once, even when the refund event is redelivered.

## Benchmark

```bash
mvn test -Dgroups=benchmark -Dsurefire.excludedGroups=none
```

Runs each strategy through three contention levels (1 seat, 50 seats, 5,000 seats) on
64 threads and prints a Markdown table: throughput, p50/p95/p99 latency, held, rejected,
errors and average attempts per request.

### Results

Measured on a MacBook (Apple Silicon, Docker Desktop, Postgres 16-alpine via Testcontainers),
64 threads:

| Scenario | Strategy | Throughput (attempts/s) | p50 ms | p95 ms | p99 ms | Held | Rejected | Errors | Avg attempts |
|---|---|---|---|---|---|---|---|---|---|
| hot seat (everyone wants 1 seat) | PESSIMISTIC | 2,108 | 27.22 | 62.04 | 74.52 | 1 | 2999 | 0 | 1.00 |
| hot seat (everyone wants 1 seat) | OPTIMISTIC | 19,071 | 2.12 | 9.33 | 19.06 | 1 | 2999 | 0 | 1.01 |
| hot seat (everyone wants 1 seat) | ATOMIC | 9,422 | 3.53 | 19.28 | 80.70 | 1 | 2999 | 0 | 1.00 |
| hot section (50 seats) | PESSIMISTIC | 4,097 | 7.63 | 49.81 | 149.32 | 50 | 4950 | 0 | 1.00 |
| hot section (50 seats) | OPTIMISTIC | 16,052 | 2.09 | 10.73 | 48.28 | 50 | 4950 | 0 | 1.01 |
| hot section (50 seats) | ATOMIC | 10,764 | 3.63 | 17.94 | 49.07 | 50 | 4950 | 0 | 1.00 |
| spread out (5,000 seats) | PESSIMISTIC | 6,098 | 6.79 | 32.16 | 55.25 | 3151 | 1849 | 0 | 1.00 |
| spread out (5,000 seats) | OPTIMISTIC | 10,310 | 4.74 | 20.06 | 39.88 | 3151 | 1849 | 0 | 1.01 |
| spread out (5,000 seats) | ATOMIC | 13,007 | 3.26 | 14.84 | 28.71 | 3151 | 1849 | 0 | 1.00 |

Pessimistic is slowest under contention, as expected: buyers queue on the row lock while
holding a pooled connection, so throughput stays low and p99 climbs with contention.
Optimistic wins on the hottest scenarios (cheap retries, no lock held between read and
write), but atomic pulls ahead as contention spreads across more seats, since it never
pays for a separate read round trip.

**Note:** `mvn test -Dgroups=benchmark -Dsurefire.excludedGroups=none` alone does not run
`HoldStrategyBenchmark` — Surefire's default include patterns (`*Test`, `*Tests`, `*TestCase`)
don't match a class named `*Benchmark`, regardless of the group filter. Add
`-Dtest=HoldStrategyBenchmark -DfailIfNoTests=false` to target it directly.

## Load test (HTTP)

```bash
brew install k6
k6 run load/hold-rush.js
k6 run -e STRATEGY=pessimistic -e SEATS=50 -e RATE=800 -e DURATION=60s load/hold-rush.js
```

Uses an arrival-rate executor: requests keep arriving at a fixed rate whether or not the
server keeps up, which exposes overload honestly. Counts 201 / 409 / 503 / other
separately, and checks at the end that the number of held seats equals the number of
201 responses.

Running k6 and the app on the same laptop means they compete for CPU. Say so when you
report numbers, or run k6 from a second machine.

## Observability

- Prometheus: http://localhost:9090 (scrapes `/actuator/prometheus` every 5 s)
- Grafana: http://localhost:3000 (admin / admin), Prometheus is pre-configured as a data source

Useful queries:

```promql
# p99 hold latency by strategy
histogram_quantile(0.99, sum by (le, strategy) (rate(seatrush_hold_seconds_bucket[1m])))

# hold outcomes per second
sum by (strategy, outcome) (rate(seatrush_hold_seconds_count[1m]))

# connection pool saturation
hikaricp_connections_pending
```

## Project layout

```
src/main/java/com/seatrush/
  event/         EventController, EventService: create events, generate seats, counts
  hold/          the three SeatHolder strategies, SeatHoldService (routing + metrics),
                 HoldController, HoldExpirySweeper
  order/         CheckoutService, IdempotencyService, OrderService, OrderFinalizer
  payment/       PaymentClient, WebhookService, PaymentReconciler
  outbox/        OutboxWriter (must run inside a transaction), OutboxRelay
  messaging/     RabbitMQ topology, RabbitOutboxPublisher, NotificationWorker, RefundWorker,
                 ProcessedMessages (idempotent consumers)
  waitingroom/   WaitingRoomService (join / admit / pass checks), WaitingRoomAdmitter
  ratelimit/     RateLimiter (Redis token bucket), RateLimitInterceptor
  mockprovider/  the deliberately unreliable fake payment provider
  web/           maps lock timeouts / pool exhaustion to 503
src/main/resources/db/migration/   Flyway schema
src/main/resources/redis/          Lua scripts: token bucket, waiting room join and admit
src/test/java/com/seatrush/hold/   concurrency tests + benchmark
load/hold-rush.js                  k6: the three locking strategies under contention
load/flash-sale.js                 k6: full buyer journey, waiting room on vs off
load/run-experiment.sh             runs both sales and writes the results table
frontend/                          React + TypeScript (Vite) demo UI
observability/                     Prometheus config, Grafana datasource + "Seat Rush" dashboard
```
