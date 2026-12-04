# Saga Pattern — OrchestratorService & Related Services

This document describes the **orchestrated saga** implemented in this repository, centered on `OrchestratorService` in **order-service**, and how it interacts with **inventory-service** and **notification-service**.

Related design notes also live in [`docs/saga-pattern.md`](docs/saga-pattern.md).

---

## 1. Overview

Each microservice owns its own database, so a classic two-phase commit is not used. Instead, order placement is modeled as a **saga**: a sequence of local transactions coordinated by a single orchestrator. If a step fails, the orchestrator runs a **compensating action** to keep business state consistent.

| Aspect | Choice |
|--------|--------|
| Style | **Orchestration** (not choreography-only) |
| Orchestrator | `order-service` → `OrchestratorService` |
| Participant (business) | `inventory-service` |
| Participant (side effects) | `notification-service` (event consumer) |
| Sync call | HTTP via **WebClient** (order → inventory stock check) |
| Async messaging | **Kafka** (events between services) |
| Resilience | Resilience4j circuit breaker + rate limiter on `OrderController` |

### Key classes

| Module | Class | Role |
|--------|-------|------|
| order-service | `OrchestratorService` | Saga coordinator: start, complete, compensate |
| order-service | `OrderController` | Entry point `POST /api/order`; CB / rate-limit fallbacks |
| order-service | `KafkaTopicConfig` | Declares the five saga topics |
| inventory-service | `InventorySagaListener` | Listens for `OrderCreatedTopic`; reserve or fail |
| inventory-service | `InventoryService` | `reserveStock` / `releaseStock` (compensation) |
| inventory-service | `InventoryController` | REST stock check + reserve/release endpoints |
| notification-service | `NotificationServiceApplication` | Listens for created / completed / cancelled order events |

---

## 2. Order status lifecycle

```text
PENDING ──────► CONFIRMED   (stock available / inventory reserved)
   │
   └──────────► CANCELLED   (any saga step fails → compensation)
```

Defined in `com.irfan.microservices.order.model.OrderStatus`.

| Status | Meaning in the saga |
|--------|---------------------|
| `PENDING` | Order persisted; saga started; waiting for inventory outcome |
| `CONFIRMED` | All line items in stock (and/or inventory reserved); happy path |
| `CANCELLED` | Failure path; compensating update applied |

---

## 3. End-to-end flow

### 3.1 Sequence (happy path)

```text
Client
  │  POST /api/order  { orderLineItemsDtoList: [...] }
  ▼
OrderController
  │  @CircuitBreaker / @RateLimiter (inventory)
  ▼
OrchestratorService.startSaga()
  │
  │  1. createOrder() → Order (orderNumber = UUID)
  │  2. status = PENDING → save PostgreSQL
  │  3. publish OrderCreatedEvent → OrderCreatedTopic
  │
  ├────────────── sync HTTP ──────────────┐
  │                                       ▼
  │                          GET /api/inventory?skuCode=...
  │                          (inventory-service: stock check)
  │                                       │
  │  4a. all in stock                     │
  │      status = CONFIRMED → save        │
  │      publish OrderCompletedTopic      │
  │      return "Order placed successfully"
  │                                       │
  │                                       ▼
  │                          (async, parallel path)
  │                          InventorySagaListener
  │                            reserveStock() → decrement qty
  │                            publish InventoryReservedTopic
  │                                       │
  │                                       ▼
  │                          OrchestratorService.handleInventoryReserved
  │                            status = CONFIRMED (if still PENDING)
  │                            publish OrderCompletedTopic
  │                                       │
  └───────────────────────────────────────┘
                                          │
                                          ▼
                           NotificationServiceApplication
                             handleOrderCompleted → log / notify
```

### 3.2 Failure path (compensation)

```text
OrchestratorService.startSaga()
  │
  │  HTTP stock check fails OR any SKU not in stock
  │  OR exception from WebClient / inventory
  ▼
catch → compensateOrder(order, reason)
  │  status = CANCELLED → save
  │  publish OrderCancelledTopic { orderNumber, reason }
  ▼
NotificationServiceApplication.handleOrderCancelled
  → log / notify user of cancellation + reason
```

Async inventory failure:

```text
InventorySagaListener
  reserveStock throws (e.g. insufficient stock)
  → publish InventoryFailedTopic { orderNumber, reason, failedSkuCodes }
  → OrchestratorService.handleInventoryFailed
       → compensateOrder(order, reason)
```

> Note: On the HTTP path, stock is **checked** (read-only) in `getProductList` (`quantity > 0`). Actual **decrement** happens in `InventoryService.reserveStock` driven by the Kafka path. The REST `POST /api/inventory/reserve` and `POST /api/inventory/release` endpoints also expose reserve/release for direct or compensating use.

---

## 4. Role of each service

### 4.1 order-service — Orchestrator (saga owner)

**Entry:** `OrderController.placeOrder` → `OrchestratorService.startSaga(orderRequest)`

**`startSaga` steps:**

1. **Create order** — map DTOs to `Order` + `OrderLineItems`, assign `orderNumber = UUID.randomUUID()`.
2. **Mark `PENDING`** — persist so the saga has a durable starting state.
3. **Emit `OrderCreatedEvent`** — Kafka topic `OrderCreatedTopic` with order number and item list (`skuCode`, `quantity`, `price`).
4. **Sync inventory check** — `callInventoryService_CheckSkuCode` uses WebClient:

   ```text
   GET http://inventory-service/api/inventory?skuCode=...&skuCode=...
   ```

5. **Branch:**
   - **All `inStock == true`** → `CONFIRMED`, save, emit `OrderCompletedTopic`, return success message.
   - **Otherwise** → throw → catch → `compensateOrder`.

**`compensateOrder(order, reason)`:**

- Sets `OrderStatus.CANCELLED`
- Saves order
- Publishes `OrderCancelledTopic` with `orderNumber` and `reason`

**Kafka listeners (async completion / failure):**

| Listener topic | Method | Action |
|----------------|--------|--------|
| `InventoryReservedTopic` | `handleInventoryReserved` | Load order → `CONFIRMED` → emit `OrderCompletedTopic` |
| `InventoryFailedTopic` | `handleInventoryFailed` | Load order → `compensateOrder(reason)` |

These are annotated with comments `// IF NEEDED ONLY !!!` — they complete the **event-driven** half of the saga when reservation is driven by `OrderCreatedTopic` rather than only by the synchronous HTTP check.

**Controller resilience (Resilience4j):**

- `@CircuitBreaker(name = "inventory", fallbackMethod = "fallbackMethod_CB")` — open circuit → generic “order again later” message.
- `@RateLimiter(name = "inventory", fallbackMethod = "fallbackMethod_RL")` — 10 requests / 10s → rate-limit message.

Config lives in `order-service` `application.properties` (window size 5, failure threshold 50%, retry 3×, timeout 3s, etc.).

---

### 4.2 inventory-service — Saga participant (stock)

**Two ways stock participates in the saga:**

| Path | Trigger | Behavior |
|------|---------|----------|
| **Sync check** | Order service `GET /api/inventory` | Read-only: `getProductList` returns `inStock` per SKU (`quantity > 0`) |
| **Async reserve** | Kafka `OrderCreatedTopic` | `InventorySagaListener` → `reserveStock` or emit failure |

**`InventorySagaListener.handleOrderCreated`:**

1. Extract SKU codes from `OrderCreatedEvent`.
2. Call `inventoryService.reserveStock(orderNumber, skuCodes)`.
3. **Success** → build `InventoryReservedEvent` (`orderNumber`, `reservedSkuCodes`) → send `InventoryReservedTopic`.
4. **Exception** → build `InventoryFailedEvent` (`orderNumber`, `reason`, `failedSkuCodes`) → send `InventoryFailedTopic`.

**`InventoryService.reserveStock` (local transaction):**

- For each SKU: load `Inventory`, if `quantity > 0` then `quantity - 1` and save; else throw `IllegalArgumentException("Insufficient stock for SKU: ...")`.
- Returns list of reserved SKU codes.

**`InventoryService.releaseStock` (compensation helper):**

- For each SKU: `quantity + 1` and save — used to undo a reservation if a later step fails (exposed as `POST /api/inventory/release`).

**REST surface used by the orchestrator / ops:**

| Method | Path | Saga use |
|--------|------|----------|
| `GET` | `/api/inventory?skuCode=...` | Sync stock check from order-service |
| `POST` | `/api/inventory/reserve` | Explicit reserve step |
| `POST` | `/api/inventory/release` | Compensating release |
| `GET` | `/api/inventory/{my-code}`, `/check-stock` | Individual / qty stock queries |

---

### 4.3 notification-service — Saga observer (downstream)

`notification-service` does **not** change order or inventory state. It is an **event-driven participant** that reacts to saga outcomes (and optionally order creation) for user-facing notifications/logging.

**Listeners** in `NotificationServiceApplication` (group `notification-group`):

| Topic | Method | Event payload |
|-------|--------|---------------|
| `OrderCreatedTopic` | `handleOrderCreated` | `orderNumber` |
| `OrderCompletedTopic` | `handleOrderCompleted` | `orderNumber` |
| `OrderCancelledTopic` | `handleOrderCancelled` | `orderNumber`, `reason` |

Each method logs a prominent banner (and is tagged `@Observed(name = "message.count")` for metrics). In a production system these would send email/SMS/push; here they demonstrate **side-effect isolation**: notifications never sit inside the critical path of the order transaction.

Consumer JSON type mapping (`application*.properties`):

```properties
spring.kafka.consumer.properties.spring.json.type.mapping=\
  orderCompleted:...OrderCompletedEvent,\
  orderCancelled:...OrderCancelledEvent
```

(Plus `OrderCreatedEvent` where that topic is consumed.)

---

## 5. Kafka contract

Topics are declared in `order-service` `KafkaTopicConfig` (and mirrored in inventory tests/config):

| Topic | Producer | Consumer(s) | Purpose |
|-------|----------|-------------|---------|
| `OrderCreatedTopic` | order-service | inventory-service, notification-service | Saga started; reserve stock / notify |
| `InventoryReservedTopic` | inventory-service | order-service | Stock reserved → confirm order |
| `InventoryFailedEvent` → **`InventoryFailedTopic`** | inventory-service | order-service | Reservation failed → compensate |
| `OrderCompletedTopic` | order-service | notification-service | Order confirmed |
| `OrderCancelledTopic` | order-service | notification-service | Order cancelled + reason |

### Event payloads (JSON)

**OrderCreatedEvent**

```json
{
  "orderNumber": "550e8400-e29b-41d4-a716-446655440000",
  "items": [
    { "skuCode": "iPhone-15", "quantity": 2, "price": 999.99 }
  ]
}
```

**InventoryReservedEvent**

```json
{
  "orderNumber": "550e8400-e29b-41d4-a716-446655440000",
  "reservedSkuCodes": ["iPhone-15"]
}
```

**InventoryFailedEvent**

```json
{
  "orderNumber": "550e8400-e29b-41d4-a716-446655440000",
  "failedSkuCodes": ["iPhone-15"],
  "reason": "Insufficient stock for SKU: iPhone-15"
}
```

**OrderCompletedEvent**

```json
{ "orderNumber": "550e8400-e29b-41d4-a716-446655440000" }
```

**OrderCancelledEvent**

```json
{
  "orderNumber": "550e8400-e29b-41d4-a716-446655440000",
  "reason": "Product is not in stock"
}
```

Producers use `JsonSerializer`; consumers use `JsonDeserializer` with `spring.json.type.mapping` so logical type names (`orderCreated`, `inventoryReserved`, …) map to each module’s event class (event classes are duplicated per service to avoid a shared library coupling).

---

## 6. Interaction matrix

| From → To | Mechanism | Data |
|-----------|-----------|------|
| order → inventory | HTTP GET (WebClient) | SKU codes; returns `InventoryResponse[]` with `inStock` |
| order → inventory | Kafka `OrderCreatedEvent` | Order number + line items for reservation |
| inventory → order | Kafka `InventoryReservedEvent` | Reserved SKUs → confirm order |
| inventory → order | Kafka `InventoryFailedEvent` | Reason + failed SKUs → compensate |
| order → notification | Kafka `OrderCompletedEvent` / `OrderCancelledEvent` / `OrderCreatedEvent` | Outcome for user notification |
| order (API) → Resilience4j | annotations on controller | Fallback responses under failure / throttling |

---

## 7. Compensating transactions

| Failure | Compensation |
|---------|----------------|
| Stock check returns any `inStock == false` | `compensateOrder` → order `CANCELLED` + `OrderCancelledTopic` |
| WebClient / unexpected exception in `startSaga` | same as above |
| `reserveStock` throws in listener | emit `InventoryFailedTopic` → orchestrator `compensateOrder` |
| Order cancelled after stock was reserved | `InventoryService.releaseStock` / `POST /api/inventory/release` restores quantity (`+1`) |

The saga guarantees that the order is never left in `PENDING` after a terminal outcome: either `CONFIRMED` or `CANCELLED`, with matching events for downstream services.

---

## 8. Step-by-step code map

### order-service

| Step | Location |
|------|----------|
| HTTP entry + resilience | `controller/OrderController.java` |
| Saga start / complete / compensate | `service/OrchestratorService.java` → `startSaga`, `compensateOrder` |
| Sync inventory call | `OrchestratorService.callInventoryService_CheckSkuCode` |
| Async inventory results | `handleInventoryReserved`, `handleInventoryFailed` |
| Order state | `model/Order`, `model/OrderStatus`, `repository/OrderRepository` |
| Events | `event/OrderCreatedEvent`, `InventoryReservedEvent`, `InventoryFailedEvent`, `OrderCompletedEvent`, `OrderCancelledEvent` |
| Topics | `config/KafkaTopicConfig.java` |
| Legacy non-saga path | `service/OrderService.placeOrder` (older flow; controller uses orchestrator) |

### inventory-service

| Step | Location |
|------|----------|
| Kafka participant | `listener/InventorySagaListener.java` |
| Reserve / release / check | `service/InventoryService.java` |
| REST API | `controller/InventoryController.java` |
| Events (local copies) | `event/OrderCreatedEvent`, `InventoryReservedEvent`, `InventoryFailedEvent` |

### notification-service

| Step | Location |
|------|----------|
| Created / completed / cancelled consumers | `NotificationServiceApplication.java` |
| Event DTOs | `OrderCreatedEvent`, `OrderCompletedEvent`, `OrderCancelledEvent` |
| Consumer config | `application*.properties` (`notification-group`, type mappings) |

---

## 9. Configuration touchpoints

**order-service** (`application.properties` / docker / kubernetes):

- `spring.kafka.bootstrap-servers=...`
- Producer `spring.json.type.mapping` for all saga event types
- Resilience4j instances: `inventory` circuit breaker, retry, timeout, rate limiter
- OTLP export to Grafana LGTM

**inventory-service:**

- Consumer group `inventory-group`
- Same type mapping for order/inventory events
- Datasource: PostgreSQL `inventory-service`

**notification-service:**

- Consumer group `notification-group`
- Type mapping for completed / cancelled (and created) events
- MongoDB for optional notification persistence (stack includes Mongo)

---

## 10. Design notes & caveats

1. **Hybrid coordination** — `startSaga` both publishes `OrderCreatedEvent` **and** performs a synchronous HTTP stock check. Confirmation can therefore happen on the HTTP path immediately; Kafka listeners provide the reservation-driven path (`IF NEEDED ONLY`).
2. **Event classes are per-module** — each service defines its own `OrderCreatedEvent` etc., aligned via Kafka JSON type mapping rather than a shared JAR.
3. **Reserve vs check** — HTTP GET only reports `quantity > 0`; actual decrement is `reserveStock`. For strict “check-then-reserve” under concurrency, prefer a single reserve step or row locking (current code decrements by `1` per SKU in the loop regardless of line-item quantity — worth aligning with `OrderItemEvent.quantity` if that becomes important).
4. **Idempotency** — not fully implemented; production sagas should idempotently handle duplicate Kafka deliveries on listeners.
5. **Release as compensation** — `releaseStock` exists for undoing reservations when a later step fails; wire it explicitly if you move fully off the sync confirm path.
6. **`OrderService` vs `OrchestratorService`** — the controller is wired to the orchestrator; `OrderService.placeOrder` is the earlier non-orchestrated implementation retained for reference.

---

## 11. Related documents

| File | Contents |
|------|----------|
| [`docs/saga-pattern.md`](docs/saga-pattern.md) | Longer design write-up (orchestration diagrams, comparisons) |
| [`docs/saga-pattern-comparison.html`](docs/saga-pattern-comparison.html) | HTML comparison of saga styles |
| [`README.md`](README.md) | Project overview, ports, quick start |
| [`AGENTS.md`](AGENTS.md) | Team roles (event-driven / backend / QA) |
| [`TASKS.md`](TASKS.md) | Development workflows |

---

**Last updated:** based on source in `order-service`, `inventory-service`, and `notification-service` (OrchestratorService saga implementation).
