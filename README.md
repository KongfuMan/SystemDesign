# System Design

Hands-on examples for learning the components commonly used in distributed systems. Each module pairs concise design notes with runnable code, so the focus is not only on theory but also on implementation, behavior, and operational trade-offs.

## Prerequisites

- Docker
- Postman

## Areas

- Caching and distributed caching
- Message queues and event streaming
- Databases, replication, and sharding
- Content delivery networks (CDNs)
- DNS and service discovery
- Load balancing and API gateways
- Distributed coordination, locks, and leader election
- Observability, resilience, and scaling

## Modules

| Module | Description |
| --- | --- |
| [distributed-cache](distributed-cache/) | Spring Boot examples for Redis Cluster patterns: TTL values, cache-aside, idempotency keys, fixed-window rate limiting, and distributed locks. |
| [virtualizaiton](virtualizaiton/) | Spring Boot API that defines and starts QEMU virtual machines through libvirt. |

New examples should be added as Maven modules and listed above.
