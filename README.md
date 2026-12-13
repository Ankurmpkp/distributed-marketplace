# Distributed Marketplace

A buyer/seller marketplace built as Spring Boot microservices. Sellers list items, buyers search
and buy them, and buyers rate sellers. The interesting part is checkout under contention: many
buyers racing for the same limited stock, with services and nodes failing in the middle.

Inventory lives in a **3-node Raft group** (Apache Ratis). A reservation is confirmed only after a
majority of nodes has written it to disk, so killing the leader mid-sale loses no confirmed order
and never oversells. That claim is checked by a test that kills the leader under load (below).

![CI](https://github.com/Ankurmpkp/distributed-marketplace/actions/workflows/ci.yml/badge.svg)

## Architecture

```mermaid
flowchart LR
    buyer([Buyer / k6]) -->|POST /orders + Idempotency-Key| order
    seller([Seller]) -->|items, stock, ratings| catalog

    subgraph order-service
        order[Checkout saga]
        outbox[(outbox table)]
    end

    order -->|price lookup| catalog[catalog-service]
    catalog --- redis[(Redis cache)]
    catalog --- catdb[(MySQL catalog)]
    order --- orddb[(MySQL orders)]
    order -->|charge / void, circuit breaker| payment[payment-service]

    order -->|reserve / commit / release| ledger
    catalog -->|create SKU, add stock, read availability| ledger
    subgraph ledger [Inventory ledger: Raft group]
        l1[ledger-1] <--> l2[ledger-2] <--> l3[ledger-3] <--> l1
    end

    outbox -->|publisher| kafka[(Kafka order-events)]
    kafka -->|sold counts| catalog
```

| Service | Stack | Responsibility |
|---|---|---|
| `ledger-node` | Java 21, Apache Ratis (gRPC) | Source of truth for stock. Deterministic state machine replicated with Raft. |
| `order-service` | Spring Boot, MySQL, Kafka, Resilience4j | Checkout saga, idempotency keys, transactional outbox, reconciler. |
| `catalog-service` | Spring Boot, MySQL, Redis, Kafka | Sellers, items, keyword and category search, seller ratings. |
| `payment-service` | Spring Boot | Payment provider simulator: idempotent charges, voids, fault injection. |
| `ledger-common` | Java | Ledger wire protocol, state logic and thread-safe Raft client, shared by the services. |

## How checkout works

```
PENDING ──reserve: no stock──────────────▶ REJECTED_OUT_OF_STOCK  (409)
   │
   ├─reserve ok ─ charge fails ─ release ──▶ PAYMENT_FAILED       (402)
   │
   └─reserve ok ─ charge ok ─ commit ok ───▶ CONFIRMED            (201)
                              commit unanswered ▶ PAID_PENDING_COMMIT (202), reconciler finishes it
```

1. **Idempotency.** Every `POST /orders` carries an `Idempotency-Key`. A unique index on the key
   means a retry, even one racing the original, returns the original order instead of buying
   twice (`Idempotent-Replayed: true`).
2. **Reserve on the ledger.** The order id is the reservation id. The ledger applies each id at
   most once, so Raft client retries during a leader election cannot double-reserve. A `RELEASE`
   for an id the ledger has never seen leaves a tombstone, so a delayed `RESERVE` arriving after
   a timeout-and-release cannot strand stock.
3. **Charge behind a circuit breaker.** After 50% of the last 20 charges fail (or 80% are slower
   than 1 s), the breaker opens and checkout fails in microseconds for 5 s instead of every
   request waiting on a timeout. Declines (402) are business answers and do not trip it. After a
   timeout the charge is voided, because its outcome is unknown.
4. **Commit, or compensate.** Success commits the reservation. Any failure after reserving
   releases it. Remote calls run outside database transactions; each status change and its outbox
   event are written in one short transaction that row-locks the order, and a final status is
   never overwritten.
5. **Reconciler.** Every 5 s it finishes orders a crash left half done: stuck `PENDING` orders
   are released (or found committed) and charges voided; `PAID_PENDING_COMMIT` commits are retried.
6. **Outbox to Kafka.** Events are published at least once by a poller using
   `SELECT ... FOR UPDATE SKIP LOCKED`, so several order-service instances can publish without
   sending the same row twice. The catalog dedupes on `eventId` in the same transaction as the
   sold-count update.

### Why Raft for inventory

Stock is the one place where a lost or duplicated write costs money: a lost reservation oversells,
a duplicated one strands stock. Putting it in a Raft group gives:

- **Durable, majority-acknowledged writes.** A reservation is acknowledged only after a majority
  has appended it to an fsynced log (`unsafe-flush` disabled).
- **One ordered history.** Every node applies the same commands in the same order, so all nodes
  agree on how many units are left. No distributed locks.
- **Linearizable reads.** Availability reads go to the leader, which first confirms it is still
  leader with a majority.
- **Automatic failover.** With 3 nodes, any 1 can fail. A new leader is elected in about a
  second (400–800 ms election timeout) and the client retries against it.

Snapshots are taken every 50,000 entries so a restarted node does not replay the whole log.

## Results

All numbers come from the scripts in [`loadtest/`](loadtest/) and the raw output is in
[`results/`](results/). Run them yourself with the commands below; numbers will differ by machine.

**Test machine:** one 4-vCPU (Intel Xeon 2.3 GHz) Linux VM, 16 GB RAM, running all 9 containers
(3 ledger nodes, 3 Spring services, MySQL, Redis, Kafka) **and** the k6 load generator. Everything
competes for the same 4 cores, so these are a floor, not a ceiling.

**Workload:** k6 virtual users place 1-unit orders back to back for 60 s against one hot item
(worst case: every order contends on the same SKU). Each order makes 2 Raft writes, 2 MySQL
transactions, a catalog lookup and a payment call (simulated provider latency 20 ms). 3% of
confirmed orders are immediately retried with the same key to check idempotency.

| Scenario | Concurrent buyers | Orders/s | p50 | p95 | p99 | Invariant checks |
|---|---|---|---|---|---|---|
| [Throughput](results/throughput-50vus) | 50 | 228 | 211 ms | 317 ms | 374 ms | all pass |
| [Throughput](results/throughput-100vus) | 100 | 261 | 370 ms | 536 ms | 622 ms | all pass |
| [Leader killed at t=20 s](results/leader-kill) | 50 | 149 | 276 ms | 500 ms | 715 ms | all pass, 0 failed requests |
| [Flash sale: 2,000 units](results/flash-sale) | 50 | 7,567 attempts | 186 ms | 328 ms | 378 ms | exactly 2,000 sold |
| [Payment provider fails 30%](results/payment-faults) | 50 | 642 confirmed | 147 ms | 242 ms | 294 ms | all reserved stock released |

Orders/s counts placed orders (confirmed + rejected), excluding the idempotency retries.

**Leader-kill run.** The Raft leader (`ledger-2`) was killed with `SIGKILL` 20 s into the run.
`ledger-1` became leader within about a second. Requests in flight waited for the new leader
(max latency 7.2 s) and none failed. All 8,920 orders k6 saw confirmed were still `CONFIRMED`
afterwards, and the restarted node caught up to the same log index (105,997) as the others.

**Payment-fault run.** With 30% of charges failing, the breaker kept opening, so most checkouts
failed fast (p95 242 ms) instead of waiting on the provider, and every reservation was released.

`verify.py` runs after every load test and fails the run unless all of these hold:

1. Never oversold: ledger `available >= 0` and `available + reserved + committed == total`.
2. Nothing stuck: no units left reserved and no orders left pending once the reconciler has run.
3. The order database and the Raft ledger agree: confirmed quantity in MySQL == units committed.
4. No confirmed order lost: every order k6 received a 201 for is `CONFIRMED` in MySQL.

For scale: the ledger alone (no HTTP or database) sustains about 1,200 reservations/s from 50
threads on the same machine (`mvn -pl ledger-node test -Dtest=LedgerBench -Dbench=1`).

## Running it

Requirements: Docker with Compose, Python 3 (for `verify.py`). Java 21 and Maven only for running
the tests outside Docker.

```bash
docker compose up -d --build --wait          # builds all images, starts 9 containers

# list an item and buy it
curl -s -XPOST localhost:8081/sellers -H 'Content-Type: application/json' -d '{"name":"Acme"}'
curl -s -XPOST localhost:8081/items -H 'Content-Type: application/json' \
  -d '{"sellerId":1,"name":"Concert ticket","category":"tickets","condition":"NEW","priceCents":2500,"keywords":["music"],"quantity":100}'
curl -s -XPOST localhost:8082/orders -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: my-first-order' -d '{"sku":"<sku from above>","qty":2}'

curl -s localhost:9101/status                # Raft role of ledger-1 (9102, 9103 for the others)
curl -s localhost:8082/admin/audit/<sku>     # database vs ledger, side by side
```

Load tests (each writes to `loadtest/out/<timestamp>/` and runs `verify.py`):

```bash
VUS=50 DURATION=60s ./loadtest/run.sh                       # throughput
VUS=50 DURATION=60s KILL_AFTER=20 ./loadtest/chaos.sh       # kill the Raft leader mid-run
STOCK=2000 VUS=50 DURATION=30s ./loadtest/run.sh            # flash sale
FAILURE_RATE=0.3 VUS=50 DURATION=30s ./loadtest/payment-faults.sh
```

Tests: `mvn verify` (Testcontainers starts MySQL and Redis, so Docker must be running).

## API

| Method | Path | Service | Notes |
|---|---|---|---|
| POST | `/sellers` | catalog | `{name}` |
| GET | `/sellers/{id}` | catalog | includes thumbs up/down and rating |
| POST | `/sellers/{id}/feedback` | catalog | `{orderId, positive}`; one rating per order |
| GET | `/sellers/{id}/items` | catalog | paged |
| POST | `/items` | catalog | `{sellerId, name, category, condition, priceCents, keywords[], quantity}` |
| GET | `/items?keyword=&category=&page=&size=` | catalog | keyword matches tags or name |
| GET | `/items/{sku}` | catalog | Redis-cached |
| PUT | `/items/{sku}/price` | catalog | evicts the cache entry |
| GET | `/items/{sku}/availability` | catalog | linearizable read from the ledger |
| POST | `/items/{sku}/stock` | catalog | `{quantity}` restock |
| POST | `/orders` | order | header `Idempotency-Key`; `{sku, qty}` |
| GET | `/orders/{id}` | order | |
| GET | `/admin/audit/{sku}` | order | order counts by status vs ledger stats |
| GET | `/admin/circuit` | order | payment circuit breaker state |
| PUT | `/admin/faults` | payment | `{latencyMs, failureRate, down}` |

## Tests

| Module | What is covered |
|---|---|
| `ledger-common` | State machine rules: idempotent reserve, rejected stays rejected on replay, release tombstones, commit/release conflicts, snapshot round trip, wire format. |
| `ledger-node` | A real 3-node Raft cluster in one JVM: 32 buyers race for 300 units while the leader is killed, then no reservation is lost and stock is conserved. A follower that was down catches up from the log. |
| `order-service` | Every saga path against real MySQL (Testcontainers) with the ledger and payment provider mocked: happy path, idempotent replay, out of stock, decline, provider error, open circuit, unanswered commit, ledger down during release, final status never overwritten, HTTP status codes. Circuit breaker against a stub HTTP server: opens on 5xx and timeouts, ignores declines, then rejects 100 calls in under 200 ms without touching the provider. |
| `catalog-service` | Against real MySQL and Redis: cache fill and eviction, keyword/category search, SQL-injection input treated as data, duplicate Kafka events applied once, one rating per order. |
| `payment-service` | Idempotent charges, declines, void-before-charge, down mode, validation. |

CI runs all of the above, then starts the Compose stack and runs a short load test, the
leader-kill test and a flash sale on every push.

## Background

This is a rebuild of a microservices marketplace I wrote for a distributed systems course in
2023. The original split buyers, sellers, a product DB and a customer DB into services talking
gRPC over SQLite, with a SOAP payment server; its Raft-replicated customer DB was never finished.
This version keeps the domain (sellers, items with category, keywords and condition, buyer
ratings) and redoes the rest: the Raft ledger is finished and tested, all SQL is parameterized,
and stock can no longer be oversold by a read-then-write race.

## Limitations and next steps

- One MySQL instance and one Kafka broker; those are single points of failure in this setup.
- No user accounts or auth yet; buyers are anonymous. Next: buyer accounts and a shopping cart.
- Ledger membership is fixed at 3 nodes; Ratis supports reconfiguration, which is not wired up.
- The payment provider is simulated in memory.
- All services share one 4-core machine in the benchmarks above; a multi-host run would show
  where the real bottleneck is.
