# Spring Boot Microservices Platform

A production-style **e-commerce microservices** platform built with **Java 21**, **Spring Boot 4.0.1**, and **Spring Cloud 2025.1.0**. It demonstrates service discovery, API gateway routing, OAuth2 security, Kafka-based saga orchestration, observability, and containerized deployment.

---

## Table of Contents

- [Architecture](#architecture)
- [Services](#services)
- [Tech Stack](#tech-stack)
- [Prerequisites](#prerequisites)
- [Quick Start](#quick-start)
- [Local Development](#local-development)
- [API Overview](#api-overview)
- [Order Saga Flow](#order-saga-flow)
- [Kafka Topics](#kafka-topics)
- [Ports & URLs](#ports--urls)
- [Observability](#observability)
- [Security](#security)
- [Testing & Coverage](#testing--coverage)
- [Building & Docker Images](#building--docker-images)
- [Kubernetes](#kubernetes)
- [Project Structure](#project-structure)
- [Documentation](#documentation)

---

## Architecture

```
                         ┌─────────────────────┐
                         │     API Gateway     │
                         │   (Spring Cloud)    │
                         │   :8080 / :8888     │
                         └──────────┬──────────┘
                                    │ OAuth2 / JWT (Keycloak)
              ┌─────────────────────┼─────────────────────┐
              │                     │                     │
              ▼                     ▼                     ▼
     ┌────────────────┐   ┌────────────────┐   ┌────────────────┐
     │ Product Service│   │ Order Service  │   │Inventory Svc   │
     │    :8087       │   │    :8085       │   │    :8082       │
     └───────┬────────┘   └───────┬────────┘   └───────┬────────┘
             │                    │  HTTP + Kafka      │
             │                    │◄──────────────────►│
             │                    │                    │
             │           ┌────────┴────────┐           │
             │           │  Kafka Broker   │           │
             │           └────────┬────────┘           │
             │                    │                    │
             │                    ▼                    │
             │           ┌────────────────┐            │
             │           │ Notification   │            │
             │           │ Service :8081  │            │
             │           └────────────────┘            │
             │                                         │
   ┌─────────┴──────┐  ┌──────────────┐  ┌─────────────┴──┐
   │ PostgreSQL     │  │ PostgreSQL   │  │ PostgreSQL     │
   │ product :5433  │  │ order  :5431 │  │ inventory:5434 │
   └────────────────┘  └──────────────┘  └────────────────┘

   Eureka Discovery :8762 · Keycloak :8080 · Grafana LGTM :3000
```

**Patterns used:**
- **Database-per-service** (polyglot persistence)
- **API Gateway** as single entry point with load-balanced routes
- **Orchestrated Saga** for order → inventory consistency
- **Event-driven** notifications via Kafka
- **Circuit breaker / retry / rate limiting** with Resilience4j

---

## Services

| Module | Responsibility | Port (local) | Database |
|--------|----------------|:------------:|----------|
| `discovery-server` | Netflix Eureka service registry | 8762 | — |
| `api-gateway` | Routing, OAuth2 resource server, observability | 8080 (8888 in Docker) | — |
| `product-service` | Product catalog CRUD | 8087 | PostgreSQL `product-service` |
| `order-service` | Order placement, saga orchestrator | 8085 | PostgreSQL `order-service` |
| `inventory-service` | Stock check / reserve / release | 8082 | PostgreSQL `inventory-service` |
| `notification-service` | Kafka consumer for order events | 8081 | MongoDB |

### Maven modules (parent `pom.xml`)

```text
com.irfan:microservices (pom)
├── product-service
├── order-service
├── inventory-service
├── notification-service
├── discovery-server
└── api-gateway
```

---

## Tech Stack

| Area | Technology |
|------|------------|
| Language / Runtime | Java 21 |
| Framework | Spring Boot 4.0.1, Spring Cloud 2025.1.0 |
| API Gateway | Spring Cloud Gateway (WebMVC) |
| Service Discovery | Netflix Eureka |
| Security | Spring Security OAuth2 Resource Server + Keycloak 26 |
| Messaging | Apache Kafka (JSON serializers, type mappings) |
| Resilience | Resilience4j (circuit breaker, retry, timeout, rate limiter) |
| Persistence | PostgreSQL (per service), MongoDB (notifications) |
| ORM | Spring Data JPA / Hibernate |
| Observability | OpenTelemetry (metrics, traces, logs) → Grafana LGTM |
| Containers | Jib (no Dockerfile required), Docker Compose |
| Orchestration | Kubernetes (kompose-generated manifests) |
| Testing | JUnit 5, Mockito, Testcontainers, JaCoCo |
| Load testing | autocannon (`benchmark/`) |

---

## Prerequisites

- **JDK 21**
- **Maven 3.9+**
- **Docker** & **Docker Compose**
- (Optional) **kubectl** for Kubernetes deployment
- (Optional) Node.js for the autocannon benchmark suite

---

## Quick Start

### 1. Build images and start the stack

```bash
# Build all modules and push images via Jib (requires Docker Hub auth)
mvn clean package jib:build -DskipTests=true \
  -Djib.to.auth.username="<your-dockerhub-user>" \
  -Djib.to.auth.password="<your-dockerhub-password>"

# Start infrastructure + services
docker compose up -d
```

Or use the helper script (edit credentials first):

```bash
./run.sh    # or run.bat on Windows
```

### 2. Start only infrastructure (for local app runs)

```bash
docker compose up -d postgres-order postgres-product postgres-inventory \
  mongodb-irfan keycloak keycloak-mysql broker grafana-lgtm
```

### 3. Run services from IDE / CLI

```bash
mvn clean package -DskipTests
java -jar order-service/target/order-service-1.0-SNAPSHOT.jar
# Activate profiles as needed:
java -jar my-app.jar --spring.profiles.active=prod,mq
```

Available Spring profiles per service: **default** (local), **`docker`**, **`kubernetes`** (and extras like `mongo` on product-service).

---

## Local Development

### Useful commands

```bash
# Full build with tests + coverage report
mvn clean test jacoco:report

# Package without tests
mvn clean package -DskipTests

# Single module
mvn -pl order-service -am clean test

# Stop / restart stack
docker compose down
docker compose up -d
docker compose up [SERVICE_NAME]
```

### PostgreSQL access (from README notes)

| DB | Host port | User | Default DB |
|----|:---------:|------|------------|
| order | 5431 | admin | order-service |
| product | 5433 | admin | product-service |
| inventory | 5434 | admin | inventory-service |

```bash
psql -U admin -p 5431 -d order-service
```

---

## API Overview

All business routes are exposed through the **API Gateway**.

### Product Service — `/api/product`

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/product` | Create product |
| `GET`  | `/api/product` | List products |

### Order Service — `/api/order`

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/order` | Place order (triggers saga) |

### Inventory Service — `/api/inventory`

| Method | Path | Description |
|--------|------|-------------|
| `GET`  | `/api/inventory` | List inventory |
| `GET`  | `/api/inventory/{my-code}` | Get by SKU/code |
| `GET`  | `/api/inventory/check-stock` | Check stock levels |
| `POST` | `/api/inventory/reserve` | Reserve stock |
| `POST` | `/api/inventory/release` | Release reserved stock |

### Discovery

| Path | Description |
|------|-------------|
| `/eureka/**` | Eureka dashboard (routed via gateway) |

> Gateway routes use `lb://service-name` for client-side load balancing through Eureka.

---

## Order Saga Flow

Implemented as an **orchestrated saga** in `order-service` (`OrchestratorService`). See [`docs/saga-pattern.md`](docs/saga-pattern.md) for the full design.

```text
Client
  │  POST /api/order
  ▼
Order Service (Orchestrator)
  1. Create Order (PENDING)          → PostgreSQL
  2. Call Inventory (HTTP/WebClient)
  3a. Success → Order CONFIRMED      → publish InventoryReserved / OrderCompleted
  4. Failure  → compensating cancel  → Order CANCELLED
        │
        ▼
Inventory Service (Kafka listener + REST)
Notification Service (consumes OrderCompleted / OrderCancelled)
```

**Resilience4j** guards the inventory call:
- Circuit breaker `inventory` (failure threshold 50%, window 5)
- Retry: 3 attempts, 5s wait
- Timeout: 3s
- Rate limit: 10 calls / 10s

---

## Kafka Topics

| Topic | Producer | Consumer(s) |
|-------|----------|-------------|
| `OrderCreatedTopic` | order-service | inventory-service |
| `InventoryReservedTopic` | inventory-service | order-service |
| `InventoryFailedTopic` | inventory-service | order-service |
| `OrderCompletedTopic` | order-service | notification-service |
| `OrderCancelledTopic` | order-service | notification-service |

JSON type mappings are configured via `spring.kafka.producer/consumer.properties.spring.json.type.mapping` so logical type names (`orderCreated`, etc.) map to concrete event classes across services.

---

## Ports & URLs

| Component | Local port | Docker port | Notes |
|-----------|:----------:|:-----------:|-------|
| API Gateway | 8080 | 8888 | Entry point for APIs |
| Discovery Server (Eureka) | 8762 | 8762 | Service registry |
| Product Service | 8087 | — | |
| Order Service | 8085 | — | |
| Inventory Service | 8082 | — | |
| Notification Service | 8081 | — | |
| Keycloak | 8080 | 8080 | Conflicts with local gateway port — prefer Docker gateway or stop local Keycloak |
| Kafka | 9092 / 29092 | same | 29092 = host, 29092/29092 internal |
| PostgreSQL order | 5431 | 5431 | |
| PostgreSQL product | 5433 | 5433 | |
| PostgreSQL inventory | 5434 | 5434 | |
| MongoDB | 27017 | 27017 | |
| Grafana LGTM | 3000 | 3000 | UI |
| OTLP gRPC / HTTP | 4317 / 4318 | same | Traces, metrics, logs |

Example (via gateway in Docker):

```bash
curl http://localhost:8888/api/product
curl -X POST http://localhost:8888/api/order -H "Content-Type: application/json" -d '{...}'
```

---

## Observability

- **OpenTelemetry** exporters on every service (metrics, traces, logs) → OTLP endpoint `:4318`
- **Grafana LGTM** (`grafana/otel-lgtm`) on port **3000** with provisioning under `grafana/`
- Trace sampling probability: `1.0` (full sampling for local/dev)
- Prometheus config available under `prometheus/`
- Each service installs an OpenTelemetry log appender (`InstallOpenTelemetryAppender`)

Open Grafana: [http://localhost:3000](http://localhost:3000)

---

## Security

- **Keycloak** realm imported from `realms/` on startup (`--import-realm`)
- Realm: `spring-boot-micro-services-realm`
- API Gateway acts as an **OAuth2 resource server** validating JWTs:

```properties
spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8080/realms/spring-boot-micro-services-realm
```

- Docker/Kubernetes profiles point the issuer at `http://keycloak:8080/...`
- Keycloak admin: `admin` / `admin` (dev defaults in compose)

---

## Testing & Coverage

| Module | Line coverage (report) | Tests |
|--------|:----------------------:|------:|
| product-service | ~94% | 15 |
| order-service | ~92% | 11 |
| inventory-service | ~98% | 18 |
| notification-service | ~89% | 11 |
| api-gateway | lower (config-heavy) | 14 |

**JaCoCo gates** (parent POM): line coverage ≥ **90%**, complexity ≥ **85%**.

```bash
mvn clean test jacoco:report
```

See [`COCVERAGE-REPORT.md`](COCVERAGE-REPORT.md) for the detailed report.

Test tooling includes **JUnit 5**, **Mockito**, and **Testcontainers** (BOM managed in the parent POM).

---

## Building & Docker Images

Images are built with **Jib** (no Dockerfile) to:

```text
registry.hub.docker.com/irfanmubasyir96/<artifactId>
```

Base image: `eclipse-temurin:21-jre`

```bash
mvn clean package jib:build -DskipTests=true \
  -Djib.to.auth.username="<user>" \
  -Djib.to.auth.password="<token>"
```

Configure `~/.m2/settings.xml` server credentials for `registry.hub.docker.com` and Docker `config.json` auth as described in `README.txt`.

Compose files:
- `docker-compose.yaml` — full local stack
- `docker-compose-ORI.yaml.bak`, `docker-compose-kafka.yaml.OKE` — backups / variants

---

## Kubernetes

Manifests and notes live under [`kubernetes/`](kubernetes/).

```bash
# Convert compose → k8s (kompose)
./kompose99 convert

# Suggested apply order
kubectl create ns bismillah
kubectl apply -f 1-databases/ -n bismillah
kubectl apply -f 2-kafka/ -n bismillah
kubectl apply -f 3-keycloak/ -n bismillah
kubectl apply -f 4-deployment-services/ -n bismillah
kubectl apply -f 5-lgtm/ -n bismillah
```

Services also provide `application-kubernetes.properties` profiles (Eureka/Keycloak/Kafka hostnames adapted for in-cluster DNS).

---

## Project Structure

```text
.
├── api-gateway/            # Spring Cloud Gateway + OAuth2
├── discovery-server/       # Eureka
├── product-service/        # Product CRUD (PostgreSQL)
├── order-service/          # Orders + saga orchestrator (PostgreSQL, Kafka)
├── inventory-service/      # Stock ops + saga participant (PostgreSQL, Kafka)
├── notification-service/   # Order event consumer (MongoDB, Kafka)
├── docker-compose.yaml     # Full local environment
├── kubernetes/             # K8s manifests / kompose notes
├── grafana/                # LGTM provisioning & data
├── prometheus/             # Prometheus config
├── realms/                 # Keycloak realm import
├── docs/                   # Saga design docs
├── benchmark/              # autocannon load tests
├── AGENTS.md               # Team roles & collaboration
├── TASKS.md                # Development workflows
└── COCVERAGE-REPORT.md     # JaCoCo coverage report
```

---

## Documentation

| Document | Contents |
|----------|----------|
| [`AGENTS.md`](AGENTS.md) | Roles, skill matrix, workflows |
| [`TASKS.md`](TASKS.md) | Feature/bugfix/infra task processes |
| [`docs/saga-pattern.md`](docs/saga-pattern.md) | Saga orchestration design |
| [`COCVERAGE-REPORT.md`](COCVERAGE-REPORT.md) | Coverage details |
| [`README.txt`](README.txt) | Ops notes, Jib auth, psql examples |
| [`kubernetes/README.txt`](kubernetes/README.txt) | kompose & kubectl walkthrough |

---

## License

Personal / learning project — no license file defined in the repository.
