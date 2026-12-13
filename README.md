# Distributed Marketplace

Work in progress (v1 being built). Spring Boot microservices for a buyer/seller marketplace:

- **ledger-node**: 3-node Raft group (Apache Ratis) that owns inventory. A reservation is acknowledged only after a majority of nodes has it on disk.
- **order-service**: checkout saga (reserve → charge → commit) with idempotency keys, a Resilience4j circuit breaker, a transactional outbox to Kafka, and a reconciler.
- **catalog-service**: sellers, items, keyword search, seller ratings; Redis-cached item reads; consumes order events.
- **payment-service**: idempotent payment-provider simulator with fault injection.

Full README, load-test results and CI coming with v1.
