# Distributed Cache Notes

## Data Consistency

In a distributed system, the application, cache, and database may run on different nodes:

```text
Application
    |
    v
Cache (Redis)
    |
    v
Database (PostgreSQL)
```

Not every use case requires strong consistency. Consider:

- Whether the system can tolerate stale data. If it cannot, use an absolute TTL and minimize the cache consistency window.
- Whether the data changes quickly while request concurrency requires caching.
- The required consistency between Redis and the persistence layer.

> Strong consistency is not possible without a distributed transaction. The practical goal is to minimize the inconsistency window and make stale reads harmless.

Redis caching reduces database load, but introduces cache consistency complexity. The core trade-off is latency versus consistency.

## Durability

Redis defaults to asynchronous persistence and replication.

| Concern | Redis default | Configuration and options |
| --- | --- | --- |
| Persistence model | Asynchronous | `appendfsync always` persists synchronously; `appendfsync everysec` persists approximately once per second; `appendfsync no` lets the OS flush; RDB snapshots provide periodic persistence without per-write durability. |
| Replication model | Asynchronous | `WAIT` waits for replica acknowledgements; `WAITAOF` waits for prior writes to reach AOF on the local server and/or replicas. |

Neither RDB nor AOF with asynchronous replication guarantees zero acknowledged-write loss during failover.

## Cache Use Cases

See the [Redis use-case documentation](https://redis.io/docs/latest/develop/use-cases/).

### Cache-Aside

Cache database reads in Redis with TTL-bounded staleness.

| Strategy | Write flow |
| --- | --- |
| Cache-aside with delete | Application updates DB -> deletes cache key -> returns. |
| Cache-aside with update | Application updates DB -> updates cache key -> returns. |
| Write-through | Application writes cache -> cache drives DB write -> returns. |
| Write-behind (write-back) | Application writes cache -> returns -> cache asynchronously writes the source-of-truth data to DB. |
| Event-driven invalidation | Application writes DB -> returns -> CDC/event consumer asynchronously invalidates or backfills cache. |

If query performance, temporary stale data, and cache memory use are not material concerns, an absolute TTL is still generally useful.

The read flow is consistent across these write strategies:

1. Read the cache.
2. On a miss, read the database.
3. Backfill the cache with a TTL. Store a null-value sentinel for a non-existent record when appropriate.
4. Return the value.

### Thundering Herd / Dog Piling

A cache stampede occurs when many application processes miss the same popular key and all read the primary database simultaneously.

One possible single-flight flow is:

1. The application calls `cache.get(productId, primary::read)`.
2. The helper runs `HGETALL` against `product:{id}`.
3. On a hit, it returns the cached hash.
4. On a miss, it acquires a Lua-backed single-flight lock and fetches from the primary.
5. It writes the value back with `HSET` and a TTL, then releases the lock.
6. Callers that did not acquire the lock wait briefly for cache population instead of issuing their own primary read.

### Session Storage

Store web sessions in Redis with TTL-based expiration.

### Real-Time Leaderboard

Use a sorted set for a single-node leaderboard:

```redis
ZADD leaderboard score playerId [score playerId]
ZSCORE leaderboard playerId
ZRANK leaderboard playerId
ZREVRANK leaderboard playerId
ZRANGE leaderboard start end WITHSCORES
```

- `ZRANK` returns ascending rank.
- `ZREVRANK` returns descending rank, highest score first.
- For horizontal scaling, partition by `playerId` and merge the shard-local top-N lists with an N-way top-N operation.

### Real-Time Counter

Redis can process hundreds of thousands of counter updates per second. If an acknowledged increment must never be lost, do not use Redis with asynchronous replication as the sole source of truth.

### Rate Limiting

Common rate-limiting algorithms:

- Fixed-window counter
- Sliding-window log
- Sliding-window counter
- Token bucket
- Leaky bucket

### Geo-Location

Use Redis GEO commands for proximity and radius queries.

### Leader Election

Leader election requires a lease, a unique owner token, expiration, and careful handling of process pauses and failover.

### Real-Time Analytics

For example, use a bitmap to record daily user login activity.

### Delay Queue

Use a sorted set scored by due time, or Redis Streams plus a consumer workflow, depending on delivery semantics.

## Messaging

### Pub/Sub

```text
Producer: PUBLISH channel message
Consumer: SUBSCRIBE channel
```

Multiple consumers can subscribe to the same channel. Every currently connected subscriber receives every published message.

Pub/Sub is ephemeral: a consumer receives only messages published after it subscribes. It does not provide message history.

Example instant-messaging design:

- Deliver live messages with Redis Pub/Sub.
- Keep several days of recent history in a sorted set, maintaining a time window.
- Read older history from the database, where request volume is lower.

### Redis Streams

Use Redis Streams when consumers need persisted messages, consumer groups, pending-entry tracking, or replay.

## Transactions: `MULTI`, `EXEC`, `DISCARD`, and `WATCH`

Redis transactions have two important properties:

1. Commands after `MULTI` are queued and execute together when `EXEC` arrives. Redis executes the transaction commands serially relative to other client commands.
2. A runtime failure in one command does not roll back previously executed commands or prevent later queued commands from running.

```redis
MULTI
SET key value
INCR counter
EXEC

DISCARD
WATCH key
```

`WATCH` enables optimistic locking. If a watched key changes before `EXEC`, Redis aborts the transaction.

![Redis transaction and WATCH flow](distributed-cache-assets/media/image2.png)

In Spring Data Redis, use `SessionCallback` when multiple operations must use the same connection, including Redis transactions.

## Distributed Locks

### Basic Evolution

![Basic distributed lock flow](distributed-cache-assets/media/image3.png)

Common concerns:

1. **Client crash after lock acquisition**: use a lease timeout.
2. **Waiting clients**: polling `SETNX` creates unnecessary Redis QPS. Pub/Sub notification can reduce polling, but callers still need robust retry and timeout behavior.
3. **Lease expires during business work**: a watchdog can renew the lease while the owner is still healthy.
4. **Incorrect unlock by a different owner**: store a UUID owner token and use a Lua compare-and-delete script.
5. **Single Redis node failure**: one lock node is a single point of failure; replication is asynchronous and cannot guarantee that a lock survives failover.

Options include a hardened single-primary deployment, Redlock, or a dedicated coordination system such as ZooKeeper. Each has different failure assumptions.

![Master-replica lock replication flow](distributed-cache-assets/media/image4.png)

### Flash-Sale Oversell Example

This code is unsafe because concurrent clients can read the same inventory value:

```java
int productCount = Integer.parseInt(jedis.get(productId));
if (productCount > 0) {
    jedis.decr(productId);
} else {
    System.out.println("Sold out");
}
```

Synchronizing on a JVM object protects only threads in one JVM. It does not protect multiple service instances.

An optimistic-lock approach uses `WATCH` and retries when the key changes:

```java
while (true) {
    redis.watch(productId);
    redis.multi();
    // Read and validate inventory, then queue the decrement.
    var result = redis.exec();
    if (result != null) {
        break;
    }
}
```

This adds retry traffic. A distributed lock with `SET key token NX PX leaseMs` and a Lua compare-and-delete release script is often easier to reason about for a short critical section, but still requires careful lease and failover handling.

## Data Persistence

### RDB

RDB creates point-in-time snapshots at configured intervals. Redis uses OS `fork()` plus copy-on-write:

- The parent continues handling requests.
- The child writes the RDB file.

### AOF

AOF appends write commands to files. It improves durability but Redis must replay commands to rebuild in-memory state after restart. Background fsync lets the main thread continue serving clients.

| Component | Purpose |
| --- | --- |
| RDB | Persists a point-in-time snapshot and can be used for full synchronization from primary to replica. |
| AOF | Persists write commands for crash recovery. |
| Replication backlog | In-memory circular buffer used for partial primary-replica resynchronization. |

## Redis Cluster

Redis Cluster combines horizontal partitioning with optional high-availability replication.

```text
High-availability replication
            ^
            |
            |
            +----------------------------------> Horizontal partitioning / scale-out
```

| Scale | Architecture | Key feature |
| --- | --- | --- |
| Less than 10 GB, simple cache | Sentinel with 1 primary + 2 replicas | No sharding; full multi-key operation support. |
| 10 GB to 1 TB, single region | OSS Cluster with 3 primaries + 3 replicas | Hash-slot sharding. |
| More than 1 TB, multi-region, budget constrained | Depends on the deployment | Active-active/proxy designs may avoid requiring smart clients. |

### High-Availability Replication

![Redis high-availability replication](distributed-cache-assets/media/image5.png)

Redis primary-replica replication is asynchronous by default, whether using Redis Sentinel or Redis Cluster. A replica promotion can therefore lose writes that had not reached the replica.

Physical deployment layers can look like:

```text
Physical server
  -> Hypervisor
    -> Virtual machine
      -> Kubernetes node
        -> Pod A -> Container 1
        -> Pod B -> Container 2, Container 3
```

It can be acceptable to run Redis Sentinel and Redis Server in isolated containers on the same VM or Kubernetes node for development. Production fault domains need deliberate placement across independent nodes or zones.

### Sharding and Hash Slots

```text
key
  |
  v
CRC16(key) % 16384
  |
  v
hash slot
  |
  v
node hosting that slot
```

| Hash-slot range | Node |
| --- | --- |
| 0-5460 | Node A |
| 5461-10922 | Node B |
| 10923-16383 | Node C |

A cluster-aware client chooses an endpoint from its topology view. During resharding or failover, the server returns redirects and the client updates its routing information.

| Event | Default behavior | Automatically rebalance slots? |
| --- | --- | --- |
| New primary joins | Joins with no slots | No; run reshard or rebalance. |
| Primary fails with an available replica | A replica may take over the primary's slots | This is failover, not rebalancing. |
| Primary fails with no replica | Its slots become unavailable | No automatic data recovery. |

Use a hash tag, such as `order:{customer-42}:summary`, to force related keys into the same slot when a multi-key cluster operation requires it.

## Redis Data Types

Redis keys are always strings. Values can use several data structures:

- String
- List
- Hash: a collection of field/value pairs
- Set
- Sorted set (`ZSET`)
- Bitmap
- GEO
- Stream
- JSON, when using the RedisJSON module
