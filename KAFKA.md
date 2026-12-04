# Apache Kafka Guide

A practical guide to Kafka concepts, partition sizing, consumer groups, Spring Boot setup, retry/DLT, and how they apply to this project (**order-service**, **inventory-service**, **notification-service**).

---

## Table of Contents

1. [What is Kafka?](#1-what-is-kafka)
2. [Topic, Partition, Offset](#2-topic-partition-offset)
3. [Broker & Replica](#3-broker--replica)
4. [Consumer Group](#4-consumer-group)
5. [Partitions vs App Instances](#5-partitions-vs-app-instances)
6. [Parallel Processing & Threading](#6-parallel-processing--threading)
7. [How Many Partitions?](#7-how-many-partitions)
8. [Producer Setup (Spring Boot)](#8-producer-setup-spring-boot)
9. [Consumer Setup (Spring Boot)](#9-consumer-setup-spring-boot)
10. [Examples in This Project](#10-examples-in-this-project)
11. [Retry & Dead Letter Topic (DLT)](#11-retry--dead-letter-topic-dlt)
12. [Kafka vs RabbitMQ](#12-kafka-vs-rabbitmq)
13. [When to Use Kafka](#13-when-to-use-kafka)
14. [Cheat Sheet](#14-cheat-sheet)

---

## 1. What is Kafka?

**Apache Kafka** is a distributed **event streaming platform**. Producers write immutable append-only records to **topics**; consumers read those records at their own pace.

| Property | Description |
|----------|-------------|
| Durability | Records persisted on disk (brokers) until retention expires |
| Throughput | High write/read throughput via sequential I/O + batching |
| Ordering | **Guaranteed per partition**, not across the whole topic |
| Replay | Consumers can re-read from an earlier **offset** |
| Decoupling | Producers and consumers never call each other directly |
| Scale-out | Add partitions / brokers / consumer instances |

In this platform Kafka carries **saga events**: `OrderCreatedTopic`, `InventoryReservedTopic`, `InventoryFailedTopic`, `OrderCompletedTopic`, `OrderCancelledTopic`.

**Broker** = one Kafka server. A cluster = one or more brokers. Clients connect via `bootstrap-servers` (here `localhost:9092`, Docker `broker:29092`).

---

## 2. Topic, Partition, Offset

### Topic

A **topic** is a named stream of records (logical category), e.g. `OrderCreatedTopic`.

### Partition

Each topic is split into **partitions** — the unit of parallelism and ordering.

```text
OrderCreatedTopic (3 partitions)
┌─────────────┐  ┌─────────────┐  ┌─────────────┐
│ Partition 0 │  │ Partition 1 │  │ Partition 2 │
│  msg0, msg3 │  │  msg1, msg4 │  │  msg2, msg5 │
│  msg6 ...   │  │  msg7 ...   │  │  msg8 ...   │
└─────────────┘  └─────────────┘  └─────────────┘
```

- A record goes to **exactly one** partition (by key hash, or round-robin if no key).
- All records **for the same key** go to the same partition → **key = ordering unit** (e.g. `orderNumber` keeps one order’s events ordered).
- Different partitions have **no ordering guarantee** between them.

### Offset

Each record in a partition has a monotonically increasing **offset** (0, 1, 2, …).

- Consumers track **committed offsets** per partition.
- After restart, a consumer resumes from the last committed offset (or `auto-offset-reset=earliest|latest` if none).

```text
Partition 0:  [0] [1] [2] [3] [4]
                      ▲
                      last committed offset → next read = 3
```

---

## 3. Broker & Replica

### Broker

A Kafka **broker** stores partitions and serves produce/fetch requests. A small cluster often runs **3 brokers** for availability.

### Replica

Each partition has:

| Term | Meaning |
|------|---------|
| **Leader** | Handles all reads/writes for that partition |
| **Followers (replicas)** | Copy the leader; catch up on ISR (in-sync replicas) |
| **Replication factor (RF)** | Total copies of each partition (leader + followers) |

**Relation replica ↔ broker:**

```text
replication_factor ≤ number_of_brokers
```

| Brokers | Typical RF | Survives |
|--------:|:----------:|----------|
| 1 | 1 | Nothing (single point of failure) |
| 3 | 2 or 3 | 1 (RF=2) or 2 (RF=3) broker failures |
| 3 | 1 (as in this repo) | 0 broker failures — data loss if that broker dies |

In this project’s `KafkaTopicConfig`:

```java
int partitionCount = 3;
int replicaCount = 1; // no replica, equal to #broker
```

Single-broker Docker Compose → RF must be **1** (cannot place a replica on a broker that does not exist). For production: 3 brokers and RF=3 (or RF=2) so leaders can fail over.

**Rule of thumb:** `RF = min(3, broker_count)` and keep `min.insync.replicas` slightly below RF for producer acks.

---

## 4. Consumer Group

A **consumer group** is a set of consumers sharing the same `group-id` that **cooperatively** consume one or more topics.

- Each **partition** of a topic is assigned to **exactly one** consumer **in the group** at a time.
- Different groups are independent: each group gets its **own** full copy of the stream (fan-out).
- Offsets are committed **per group, per partition**.

This project:

| Service | `group-id` | Topics |
|---------|------------|--------|
| notification-service | `notification-group` | OrderCreated, OrderCompleted, OrderCancelled |
| inventory-service | `inventory-group` | OrderCreated (+ related) |
| order-service (listeners) | `order-group` | InventoryReserved, InventoryFailed |

Same topic, **different groups** → both inventory and notification receive `OrderCreatedTopic` independently.

```text
                    OrderCreatedTopic
              ┌──────────┴──────────┐
              ▼                     ▼
     group inventory-group   group notification-group
     (inventory-service)     (notification-service)
```

---

## 5. Partitions vs App Instances

**Assignment rule:** partitions are assigned across consumers **in the same group**; **more partitions than consumers** means some consumers own multiple partitions; **more consumers than partitions** means some consumers sit **idle**.

Example: topic with **partitions 0, 1, 2** (one topic, one group).

### App instance count = 1

```text
app-1  →  partition 0, 1, 2
app-2  →  (none)
```

### App instance count = 2

```text
app-1  →  partition 0, 1
app-2  →  partition 2
```

(Exact split can be 0,1 vs 2 or 0,2 vs 1 depending on assignor; **count per consumer** is what matters.)

### App instance count = 3

```text
app-1  →  partition 0
app-2  →  partition 1
app-3  →  partition 2
```

### App instance count = 4 (extra)

```text
app-1  →  partition 0
app-2  →  partition 1
app-3  →  partition 2
app-4  →  idle (no partition)
```

**Implications:**

- Effective parallelism = **min(partition_count, consumer_count)** per topic.
- Scale consumers only up to partition count; beyond that add partitions (careful: reassignment can briefly pause consumers).
- Within one group, **a partition is never consumed by two members at once** (avoids double-processing under normal rebalances).

---

## 6. Parallel Processing & Threading

### Can Kafka do parallel processing with partitions?

**Yes.** Partitions are the parallelism unit:

- Multiple consumer instances (or listener threads) process **different partitions** at the same time.
- Throughput scales with partition count (and instances), up to cluster/CPU limits.

```text
Partition 0 ──► consumer A thread(s)
Partition 1 ──► consumer B thread(s)   →  parallel across partitions
Partition 2 ──► consumer C thread(s)
```

### Can a partition only be handled by a single thread of a consumer group at one time?

**Effectively yes for correctness within a group:**

- At a given time, **one consumer process in the group** owns a partition.
- Default `concurrency` in Spring Kafka: **one listener thread per assigned partition** for that consumer.
- You **must not** run two threads in the **same group** on the same partition concurrently → risks duplicate processing and out-of-order offsets for that partition.

**Ordering:**

- Messages **within one partition** are processed in offset order by that single consumer path.
- Messages **across partitions** run in parallel → no global order.

**Spring Kafka concurrency:**

```yaml
spring.kafka.listener.concurrency: 3
```

- Creates up to 3 consumer threads **inside one process**.
- Those threads still share **one** `group-id`; partitions are split among the threads (and among processes in the group).
- Total consumers in the group ≈ instances × concurrency → still limited by partition count.

#### Does `concurrency: 3` cause duplicate processing?

**No.** `spring.kafka.listener.concurrency: 3` does **not** cause duplicates, because all 3 threads use the **same `group-id`** and form **one consumer group**. Kafka assigns each partition to **exactly one** consumer in that group at a time — including across threads in the same process:

```text
Topic partitions: 0, 1, 2
group-id = notification-group, concurrency = 3

thread-1 → partition 0
thread-2 → partition 1
thread-3 → partition 2
```

This is the **same rule** as multiple app instances: more threads/partitions for **speed**, single owner per partition for **safety**.

**When duplicates *can* happen (not because of `concurrency` alone):**

| Scenario | Duplicates? |
|----------|-------------|
| `concurrency: 3`, same group | **No** — partitions split, no overlap |
| Two processes, **same** group-id | **No** — rebalance keeps one member per partition |
| Two processes, **different** group-ids | **Yes** (by design) — each group gets a full stream copy |
| Crash after handling, before offset commit | **Yes** — at-least-once; use idempotent handlers |
| Rebalance while a message is in flight | **Possible** — partition reassigned before commit |

**Rule of thumb:** speed → more partitions + concurrency/instances in the group; duplicates → multi-group fan-out or uncommitted offsets, not `concurrency: 3`.

---

## 7. How Many Partitions?

### Best-practice guide

1. **Measure or estimate** single-consumer throughput (msg/s or MB/s) for your payload and handler cost.
2. **Target cluster throughput** (msg/s).
3. **Partitions ≥ ceil(target rate / per-consumer rate)**.
4. Add headroom (often 20–30%+) for growth, rebalances, and uneven key distribution.
5. Respect broker limits: too many partitions increase metadata, file handles, and recovery time (practical cap often low thousands per cluster).

### Formula

```text
partition_count ≥ ceil( target_msg_per_sec / consumer_msg_per_sec )
```

### Example (your case)

| Metric | Value |
|--------|------:|
| Consumer rate | 5,000 msg/s |
| Target rate | 20,000 msg/s |

```text
partitions ≥ ceil(20000 / 5000) = ceil(4.0) = 4
```

**→ Use at least 4 partitions** so 4 consumers (or 4 partition-threads) can run in parallel and hit 20k msg/s.

Then:

- Run **≥ 4** app instances (or concurrency) **in the same group**.
- If only 1 instance with `concurrency=1`, you still process ~5k msg/s even with 4 partitions — **partitions alone do not speed one slow consumer**.
- Prefer more partitions than instances if you expect scale-out later.

### Other sizing factors

| Factor | Effect |
|--------|--------|
| Key skew | Hot key → one partition hot → bottleneck regardless of count |
| Ordering requirement | Need order per orderNumber → same key → same partition (OK) |
| Rebalance time | Very high partition counts → slower rebalances |
| Broker count | Spread partitions evenly across brokers |

This repo uses **`partitionCount = 3`** for saga topics — fine for demo throughput; scale with the formula above for production.

---

## 8. Producer Setup (Spring Boot)

### Dependency

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-kafka</artifactId>
</dependency>
```

### Configuration (order-service producer)

From `order-service/src/main/resources/application.properties`:

```properties
spring.kafka.bootstrap-servers=localhost:9092

spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer
spring.kafka.producer.value-serializer=org.apache.kafka.support.serializer.JsonSerializer
# type mapping: short type name → class (avoids @class in JSON)
spring.kafka.producer.properties.spring.json.type.mapping=\
  orderCreated:com.irfan.microservices.order.event.OrderCreatedEvent,\
  inventoryReserved:com.irfan.microservices.order.event.InventoryReservedEvent,\
  inventoryFailed:com.irfan.microservices.order.event.InventoryFailedEvent,\
  orderCompleted:com.irfan.microservices.order.event.OrderCompletedEvent,\
  orderCancelled:com.irfan.microservices.order.event.OrderCancelledEvent
```

### Sending messages

Injected `KafkaTemplate<String, Object>`:

```java
kafkaTemplate.send("OrderCreatedTopic", orderCreatedEvent);
kafkaTemplate.send("OrderCompletedTopic", new OrderCompletedEvent(order.getOrderNumber()));
kafkaTemplate.send("OrderCancelledTopic",
        new OrderCancelledEvent(order.getOrderNumber(), reason));
```

### Partition key: what `send(...)` does

`KafkaTemplate.send` has two common overloads:

```java
// 1) Topic + value only → key is null
kafkaTemplate.send("NotificationTopic", new OrderPlacedEvent(order.getOrderNumber()));

// 2) Topic + key + value → key used for partitioning
kafkaTemplate.send("NotificationTopic", order.getOrderNumber(),
        new OrderPlacedEvent(order.getOrderNumber()));
```

#### Example from this codebase (no key)

```java
// OrderService.placeOrder (legacy path)
kafkaTemplate.send("NotificationTopic", new OrderPlacedEvent(order.getOrderNumber()));
```

| Aspect | Behavior |
|--------|----------|
| **Partition key** | **None** (`null`) |
| **Partition choice** | Default partitioner (e.g. sticky / round-robin among partitions) |
| **Ordering** | No guarantee that all events for the same `orderNumber` share a partition |
| **Overload used** | `send(String topic, T data)` |

The saga sends in `OrchestratorService` / `InventorySagaListener` also omit a key:

```java
kafkaTemplate.send("OrderCreatedTopic", orderCreatedEvent);
kafkaTemplate.send("OrderCompletedTopic", new OrderCompletedEvent(...));
kafkaTemplate.send("OrderCancelledTopic", new OrderCancelledEvent(...));
```

→ Same situation: **key = null**, partition chosen without hashing `orderNumber`.

#### When you need a partition key

Pass the key explicitly so Kafka hashes it and **same key → same partition** (per-order ordering):

```java
kafkaTemplate.send(
    "NotificationTopic",
    order.getOrderNumber(),  // partition key (String)
    new OrderPlacedEvent(order.getOrderNumber())
);
```

| Aspect | With key = `orderNumber` |
|--------|---------------------------|
| Partition | `hash(key) % partitionCount` |
| Ordering | All events for one order → one partition → ordered for that order |
| Load | Keys should be well distributed (avoid one hot key) |

**Rule of thumb:** if consumers must process events for one entity in order, set that entity id as the key (`orderNumber`, `customerId`, …). If only aggregate throughput matters and global order is unnecessary, a null key is fine.

#### Does a partition key make consumers read faster?

**No — using a key does not make consumers read faster.**

The key only controls **which partition** receives the record (routing / ordering), not how fast a consumer can process data.

| Effect of key | Faster reads? |
|---------------|:-------------:|
| Same key → same partition | No (routing only) |
| Per-key / per-order ordering | No (correctness) |
| Spread load across partitions | Only if keys are diverse and well balanced |

**What actually affects consumer read speed:**

- Consumer handler throughput (CPU, DB/network work per message)
- **Partition count** (more partitions → more parallel consumers)
- Fetch/batch settings (`max-poll-records`, fetch sizes)
- Number of consumer instances in the group vs partitions

**Caveats (can be *slower* with a key):**

1. **Hot key** — many messages with one key → one partition → one consumer path → bottleneck.
2. **Poor balance** — skewed keys → uneven partition load.
3. **Null key** — often **better spread** (default partitioner); same overall throughput if you do not need ordering.

| Goal | Use key? |
|------|----------|
| Max throughput, no order need | Null key is often fine |
| Order per `orderNumber` | Yes — key = `orderNumber` (ordering, not speed) |
| Parallel processing | More **partitions** + more **consumers**, not the key itself |

**Summary:** key = **ordering & co-location**; partitions + consumers = **speed**.

### Topic creation (admin)

`KafkaTopicConfig` declares topics at startup:

```java
int partitionCount = 3;
int replicaCount = 1; // equals #broker in single-node compose

@Bean
public NewTopic orderCreatedTopic() {
    return TopicBuilder.name("OrderCreatedTopic")
            .partitions(partitionCount)
            .replicas(replicaCount)
            .build();
}
// ... InventoryReservedTopic, InventoryFailedTopic,
//     OrderCompletedTopic, OrderCancelledTopic
```

### Useful producer settings (production)

| Property | Purpose |
|----------|---------|
| `acks=all` | Wait for in-sync replicas (durability) |
| `retries` / delivery timeout | Handle transient broker errors |
| `enable.idempotence=true` | Safe retries without duplicates |
| `linger.ms`, `batch.size` | Throughput tuning |
| Message **key** | Partition by `orderNumber` for per-order order |

---

## 9. Consumer Setup (Spring Boot)

### Configuration (notification-service)

From `notification-service/src/main/resources/application.properties`:

```properties
spring.kafka.bootstrap-servers=localhost:9092
spring.kafka.consumer.group-id=notification-group
spring.kafka.consumer.auto-offset-reset=earliest
spring.kafka.consumer.key-deserializer=org.apache.kafka.common.serialization.StringDeserializer
spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.JsonDeserializer
spring.kafka.consumer.properties.spring.json.type.mapping=\
  orderCreated:com.irfan.microservices.notification.OrderCreatedEvent,\
  orderCompleted:com.irfan.microservices.notification.OrderCompletedEvent,\
  orderCancelled:com.irfan.microservices.notification.OrderCancelledEvent
```

| Setting | Meaning |
|---------|---------|
| `group-id` | Consumer group identity |
| `auto-offset-reset=earliest` | If no committed offset, read from beginning of partition |
| JSON deserializer + type mapping | Map `"type":"orderCompleted"` style headers/logical types to Java classes |

### Listening

```java
@KafkaListener(topics = "OrderCompletedTopic", groupId = "notification-group")
@Observed(name = "message.count")
public void handleOrderCompleted(OrderCompletedEvent event) {
    log.info("ORDER COMPLETED - Order Number: {}", event.getOrderNumber());
}
```

`groupId` can also be set only on the annotation (overrides property for that listener).

### Typical consumer tuning

| Property | Purpose |
|----------|---------|
| `max-poll-records` | Batch size per poll |
| `fetch-min-size` / `fetch-max-wait` | Throughput vs latency |
| `enable-auto-commit=false` + after-commit | Safer manual control (Spring usually manages commits) |
| `listener.concurrency` | Threads per container (see §6) |

---

## 10. Examples in This Project

### 10.1 Producer — order-service (saga orchestrator)

```text
POST /api/order
   → OrchestratorService.startSaga()
        → kafkaTemplate.send("OrderCreatedTopic", orderCreatedEvent)
        → ... stock check via HTTP ...
        → kafkaTemplate.send("OrderCompletedTopic", ...)  // success
        → compensateOrder() → kafkaTemplate.send("OrderCancelledTopic", ...)
```

Also produces inventory outcomes when acting as listener:

- `InventoryReservedTopic` → confirm order  
- `InventoryFailedTopic` → compensate  

### 10.2 Consumer + producer — inventory-service

```text
@KafkaListener(topics = "OrderCreatedTopic", groupId = "inventory-group")
handleOrderCreated(...)
   → inventoryService.reserveStock(...)
   → send InventoryReservedTopic
   → or on error send InventoryFailedTopic
```

Config: `application.properties` — `inventory-group`, JSON deserializers/serializers, type mapping for order/inventory events.

### 10.3 Consumer — notification-service

```text
OrderCreatedTopic   → handleOrderCreated   (notify “order placed”)
OrderCompletedTopic → handleOrderCompleted (notify success)
OrderCancelledTopic → handleOrderCancelled (notify failure + reason)
```

All under `notification-group`, with retry + DLT on the created listener (next section).

### 10.4 End-to-end event flow

```text
order-service                inventory-service           notification-service
     │                              │                            │
     │── OrderCreatedTopic ───────►│                            │
     │                              │── reserve stock            │
     │                              │── InventoryReserved/Failed │
     │◄─────────────────────────────┤                            │
     │── OrderCompleted/Cancelled ─────────────────────────────►│
     │── OrderCreatedTopic (also) ─────────────────────────────►│
```

---

## 11. Retry & Dead Letter Topic (DLT)

### Why?

A poison message (bad JSON, business error) must not **block a partition forever** or crash the app. Strategy:

1. **Retry** transient failures with backoff.
2. After max attempts → move to **Dead Letter Topic** (`<topic>.DLT` by default).
3. **Alert / park / manually replay** from DLT — main topic keeps flowing.

### Pattern in NotificationServiceApplication.java

```java
@RetryableTopic(
        attempts = "4", // 1 initial attempt + 3 retries
        backOff = @BackOff(delay = 1000, multiplier = 2.0),  // 1s, 2s, 4s
        exclude = {IllegalArgumentException.class} // skip retries for fatal errors
)
@KafkaListener(topics = "OrderCreatedTopic", groupId = "notification-group")
@Observed(name = "message.count")
public void handleOrderCreated(OrderCreatedEvent event) {
    log.info("ORDER CREATED - Order Number: {}", event.getOrderNumber());
}

@DltHandler
public void handleDlt(String message, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
    log.error("Message exhausted all retries and landed in DLT [{}]: {}", topic, message);
    // Save to database, alert monitoring, or trigger manual recovery
}
```

**How `@RetryableTopic` works:**

| Aspect | Behavior |
|--------|----------|
| Attempts | 4 total: try + 1s, 2s, 4s delays (multiplier 2.0) |
| Retry topics | Spring creates retry topics (e.g. `OrderCreatedTopic-retry-0`, …) and finally `OrderCreatedTopic.DLT` |
| `exclude` | `IllegalArgumentException` → **no retry**, go to DLT immediately (fatal) |
| Other exceptions | Eligible for retry until attempts exhausted → DLT |
| `@DltHandler` | Invoked when a message is published to the DLT |

**DLT handling options:**

- Log + metrics/alert (current code)
- Persist to DB for admin replay
- Fix data → reprocess from DLT to main topic
- Enable **auto DLT retry** (`autoCommitOnDlt`, `dltStrategy`) if the consumer recovers

**Also common:**

- `@Recover` method for recovery after retries
- DLT **consumer** with a different group to process dead letters separately
- Idempotent handlers so retries do not duplicate side effects

---

## 12. Kafka vs RabbitMQ

| Dimension | Kafka | RabbitMQ |
|-----------|-------|----------|
| Model | Distributed **log** (append, retain) | Message **broker** (queue, often consumed once) |
| Delivery | Consumers **pull** by offset | Broker **pushes** (or AMQP pull) to queue consumers |
| Retention | Time/size based → **replay** | Typically **remove** after ack |
| Routing | Topic + partition + key | Exchanges, bindings, routing keys (flexible) |
| Ordering | Per **partition** | Per **queue** |
| Throughput | Very high (batching, sequential I/O) | Good; more per-message overhead |
| Latency | Low ms; optimized for throughput | Low ms; often lower for tiny loads |
| Consumer work queue | Competing consumers **per partition** in a group | Competing consumers on a queue |
| Fan-out to many systems | Multiple **groups**, each reads full stream | Exchanges → multiple queues |
| Protocol | Kafka proprietary + HTTP | AMQP, MQTT, STOMP |
| Ecosystem | Kafka Streams, Connect, exactly-once (transactional), schema registry | Management UI, plugins, priority, TTL, DLX built-in |
| Ops | Cluster, partition/replica tuning | Simpler single broker for small apps |
| Poison messages | Retry topics + **DLT** patterns | DLX / quorum queues / redelivery |
| Use when | Event sourcing, streams, analytics, replay, high volume microservices events | Task queues, RPC-style workflows, complex routing, classic job queues |

**RabbitMQ** ≈ smart broker for routing & work queues.  
**Kafka** ≈ dumb log for high-scale event streams and replayable history.

They can coexist: Kafka for domain events, RabbitMQ for background jobs.

---

## 13. When to Use Kafka

**Good fit:**

- High-volume event streaming between microservices (this saga)
- Audit / event log that must be **replayable**
- Multiple independent consumers of the same events
- Stream processing (aggregations, CDC)
- Decoupling producers from slow downstreams (buffering)

**Prefer RabbitMQ (or a plain queue) when:**

- Classic work queue with per-message acks and complex routing
- Low volume, simple task dispatch
- You need priority queues / message TTL as first-class features
- Ops simplicity on a small deployment

---

## 14. Cheat Sheet

```text
Topic       = named log (e.g. OrderCreatedTopic)
Partition   = ordered slice of a topic; unit of parallelism & ordering
Offset      = index of a record inside a partition
Broker      = Kafka server node
Replica     = copy of a partition; RF ≤ broker count
Partition key
            = optional key on send(); null → default partitioner;
              same key → same partition (e.g. orderNumber)
            send(topic, data)           → key = null
            send(topic, key, data)      → key used for partitioning
Consumer group (group-id)
            = set of consumers sharing one offset cursor per partition;
              one partition → one member of the group at a time

Parallelism = across partitions (and across groups for fan-out)
Single partition in a group = single consumer path (safe ordering)

partitions ≥ ceil(target_rate / consumer_rate)
  e.g. ceil(20000 / 5000) = 4

More instances than partitions → idle consumers
Fewer instances than partitions → each instance owns several partitions

Retry + DLT
  @RetryableTopic(attempts, backOff, exclude) + @KafkaListener
  + @DltHandler  → park poison messages after retries
```

### Project defaults (summary)

| Item | Value in this repo |
|------|--------------------|
| Bootstrap (local) | `localhost:9092` |
| Bootstrap (Docker) | `broker:29092` |
| Saga topic partitions | 3 |
| Replication factor | 1 (single broker) |
| notification group | `notification-group` |
| inventory group | `inventory-group` |
| order listeners group | `order-group` |
| Auto offset reset | `earliest` |
| Retry (OrderCreated → notification) | 4 attempts, 1s ×2ⁿ backoff, exclude IAE → DLT |

### Related docs

| File | Contents |
|------|----------|
| [`SAGA-PATTERN.md`](SAGA-PATTERN.md) | Orchestrated saga across order / inventory / notification |
| [`docs/saga-pattern.md`](docs/saga-pattern.md) | Longer saga design notes |
| [`README.md`](README.md) | Project overview, ports, quick start |
| [`docker-compose.yaml`](docker-compose.yaml) | Kafka `broker` service definition |

---

**Applies to:** `order-service`, `inventory-service`, `notification-service` Kafka configuration and listeners as of the current codebase.
