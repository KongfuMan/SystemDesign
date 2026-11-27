# Redis Patterns Demo

Spring Boot REST examples using the local three-node Redis Cluster:

```text
redis-shard-1.test:7001
redis-shard-2.test:7002
redis-shard-3.test:7003
```

Start the application:

```bash
mvn spring-boot:run
```

The API listens on `http://localhost:8091`.

## String With TTL

```bash
curl -X POST "http://localhost:8091/api/redis/kv/theme?value=dark&ttlSeconds=60"
curl "http://localhost:8091/api/redis/kv/theme"
```

## Cache-Aside

The first request simulates a database read and populates Redis. Later requests use the cached value until its TTL expires.

```bash
curl "http://localhost:8091/api/redis/cache/customer-42?ttlSeconds=30"
```

## Idempotency Key

The first request reserves a key with `SET NX` and a TTL. Repeated requests return `DUPLICATE`.

```bash
curl -X POST "http://localhost:8091/api/redis/idempotency/payment-123?ttlSeconds=3600"
```

## Fixed-Window Rate Limit

An atomic Lua script increments a counter and assigns its expiry only on the first request in the window.

```bash
curl -X POST "http://localhost:8091/api/redis/rate-limit/alice?limit=5&windowSeconds=60"
```

## Distributed Lock

The endpoint acquires `SET NX PX` with a random owner token. A Lua script deletes the key only if the caller still owns it.

```bash
curl -X POST "http://localhost:8091/api/redis/lock/report?leaseMs=5000&holdMs=1000"
```

All demo keys begin with `demo:`. The Lua scripts each access exactly one key, so they are valid for Redis Cluster.
