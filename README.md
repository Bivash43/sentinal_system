# Project Sentinal

[![Java](https://img.shields.io/badge/Java-21-blue)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.x-6DB33F)](https://spring.io/projects/spring-boot)
[![Python](https://img.shields.io/badge/Python-3.11-yellow)](https://www.python.org/)
[![uv](https://img.shields.io/badge/uv-Python_Packaging-DE5FE9)](https://docs.astral.sh/uv/)
[![Docker Compose](https://img.shields.io/badge/Docker_Compose-Local_Stack-2496ED)](https://www.docker.com/)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](./LICENSE)

Event-driven fraud detection pipeline built with a Spring Boot REST API, Apache Kafka, a Python XGBoost ML worker, PostgreSQL, Redis, MLflow, Prometheus/Grafana, and OpenTelemetry/Jaeger distributed tracing.

## Key Capabilities

- **Event-Driven Microservices:** Decouples fast HTTP transaction ingestion from asynchronous ML inference via Kafka (`32` partitions).
- **Hybrid Fraud Detection:** Combines real-time Redis velocity rules (protected by a Resilience4j circuit breaker) with vectorized XGBoost scoring.
- **Reliable Messaging:** Uses a Transactional Outbox with broker-confirmed Kafka publishing (`acks=all`), bounded batch polling, retry caps, ShedLock distributed locking, idempotent result consumption, and a Dead Letter Queue (`.DLT`).
- **Security & RBAC:** Stateless JWT access tokens (`15m`), SHA-256 hashed rotating refresh tokens (`7d`) with atomic rotation and scheduled expired-token cleanup, real-time disabled/deleted account enforcement, Redis-backed login/refresh rate limiting (`429` + `Retry-After`), role-based access control, and structured 403 audit logging.
- **Observability & MLOps:** End-to-end OpenTelemetry traces in Jaeger (across Java -> Kafka -> Python), Prometheus metrics + Grafana dashboards, and MLflow model registry integration.

## Table of Contents

- [Architecture](#architecture)
- [Tech Stack](#tech-stack)
- [Quick Start](#quick-start)
- [Authentication and RBAC](#authentication-and-rbac)
- [API Examples](#api-examples)
- [Manual Test Script](#manual-test-script)
- [Configuration](#configuration)
- [Continuous Integration & Testing](#continuous-integration--testing)
- [Observability](#observability)
- [Contributing](#contributing)
- [Changelog](#changelog)
- [Roadmap](#roadmap)
- [License](#license)

## Architecture

```text
Client -> Spring Boot API -> Redis (Velocity Guard + Resilience4j Circuit Breaker)
                 |
                 v
           PostgreSQL (Liquibase: transactions + outbox_events + shedlock)
                 |
                 v  [OutboxScheduler + ShedLock -> broker-ACK Kafka publish]
           Kafka (transactions - 32 partitions | transactions.DLT)
                 |
                 v
     Python ML Worker (XGBoost Vectorized Micro-Batching via MLflow, /metrics & /health)
                 |
                 v
           Kafka (fraud_results - 32 partitions | fraud_results.DLT)
                 |
                 v
       Spring Consumer -> PostgreSQL (APPROVED / FRAUD_FLAGGED)
```

AuthN/AuthZ layer:

```text
Client -> POST /api/auth/login -> JWT (15m) + Refresh Token (7d)
Client + Bearer JWT -> protected APIs
RBAC -> endpoint + @PreAuthorize method checks
403 -> SECURITY_AUDIT log + Prometheus counter
```

### Services

- `sentinal_backend`: Java 21 / Spring Boot REST API, request validation, Redis velocity checks, Liquibase schema migrations, ShedLock-guarded Transactional Outbox (at-least-once broker-confirmed Kafka delivery with bounded batching, retry caps, and scheduled cleanup), idempotent Kafka consumer, explicit 32-partition topic/DLT provisioning (`transactions`, `transactions.DLT`, `fraud_results`, `fraud_results.DLT`), and unified Dead Letter Queue auditing.
- `sentinal_ml`: Python 3.11 Kafka-only worker managed with `uv` (`pyproject.toml` + `uv.lock`) with lazy/retried MLflow `Production` model loading, raw-bytes per-message schema validation, `transactions.DLT` dead-letter routing, vectorized micro-batch XGBoost scoring, graceful `SIGTERM`/`SIGINT` shutdown, structured JSON logging, lightweight stdlib `/metrics` + `/health` HTTP probes, and OpenTelemetry trace propagation.
- `docker-compose.yml`: Local infrastructure stack for PostgreSQL 15, Redis, Kafka, Prometheus, Grafana, MLflow Tracking Server, Jaeger (OTLP tracing), and the `ai-worker` container.

## Tech Stack

| Area | Technology |
| --- | --- |
| Backend | Java 21, Spring Boot 4, Spring Data JPA, Spring Security, Spring Kafka, Liquibase, Resilience4j, ShedLock |
| ML Worker | Python 3.11, `uv`, `kafka-python`, `pandas`, `scikit-learn`, `xgboost`, `prometheus-client`, `ruff`, `mypy` |
| MLOps | MLflow 2.10.x (PostgreSQL backend store) |
| Data | PostgreSQL 15, Redis |
| Messaging | Apache Kafka |
| Observability | Spring Actuator, Micrometer, OpenTelemetry, Jaeger, Prometheus, Grafana |
| Infra & CI | Docker Compose, Testcontainers, GitHub Actions |

## Quick Start

### Prerequisites

- Java 21+
- Maven 3.9+ (or use the included `./mvnw` / `.\mvnw.cmd` wrapper)
- Python 3.11+ and [`uv`](https://docs.astral.sh/uv/getting-started/installation/)
- Docker + Docker Compose

### 1) Configure environment files

Copy the root and ML environment templates and adjust credentials as needed:

```bash
cp .env.example .env
cp sentinal_ml/.env.example sentinal_ml/.env
```

### 2) Start infrastructure

```bash
docker compose up -d --build
```

Compose waits for `postgres` and `kafka` healthchecks before starting `ai-worker`.

### 3) Run the Spring Boot backend

```bash
cd sentinal_backend
./mvnw spring-boot:run          # Linux / macOS
# .\mvnw.cmd spring-boot:run    # Windows PowerShell
```

### 4) Run the ML worker locally (optional, if not using the Docker `ai-worker`)

```bash
cd sentinal_ml
uv sync
uv run python -m src.worker
```

### 5) Run tests and Python quality checks

**Backend tests** (requires Docker running locally for Testcontainers):

```bash
cd sentinal_backend
./mvnw test                     # Linux / macOS
# .\mvnw.cmd test               # Windows PowerShell
```

**Python quality checks & unit tests:**

```bash
cd sentinal_ml
uv sync
uv run ruff check .
uv run mypy src
uv run python -m unittest discover -s tests -p "test_*.py" -v
```

## Authentication and RBAC

### Login flow

1. Authenticate via `POST /api/auth/login` with bootstrap admin credentials.
2. Copy the returned JWT `token` (and `refreshToken` for renewal).
3. Send `Authorization: Bearer <token>` on protected endpoints.

### Authorization model

- `POST /api/auth/login` is public.
- `POST /api/auth/refresh` is public.
- `POST /api/auth/logout` is protected (requires Bearer token).
- `POST /api/transactions/analyze` requires `ANALYST` or `ADMIN`.
- `/api/users/*` supports RBAC CRUD:
  - Create/Update/Delete: `ADMIN`
  - List/Get: `ADMIN` or `ANALYST`
  - `/api/users/me`: any authenticated user
- `/api/roles/*` is restricted to the seeded bootstrap admin username only.

## API Examples

### 1) Login

- **Endpoint:** `POST /api/auth/login`
- **URL:** `http://localhost:8080/api/auth/login`

```json
{
  "username": "admin",
  "password": "change-me-admin"
}
```

Response:

```json
{
  "token": "<jwt-access-token>",
  "refreshToken": "<jwt-refresh-token-uuid>",
  "username": "admin",
  "role": "ADMIN"
}
```

### 2) Refresh Token (public)

- **Endpoint:** `POST /api/auth/refresh`
- **URL:** `http://localhost:8080/api/auth/refresh`

```json
{
  "refreshToken": "<jwt-refresh-token-uuid>"
}
```

Response:

```json
{
  "accessToken": "<new-jwt-access-token>",
  "refreshToken": "<new-jwt-refresh-token>"
}
```

### 3) Logout (protected)

- **Endpoint:** `POST /api/auth/logout`
- **Headers:** `Authorization: Bearer <jwt-access-token>`
- **URL:** `http://localhost:8080/api/auth/logout`

Response:

```text
Log out successful
```

### 4) Analyze Transaction (protected)

- **Endpoint:** `POST /api/transactions/analyze`
- **Headers:** `Authorization: Bearer <jwt-token>`
- **URL:** `http://localhost:8080/api/transactions/analyze`

```json
{
  "amount": 1250.0,
  "cardNumber": "4111111111111111",
  "currency": "USD",
  "merchantId": "M_8821",
  "features": [-0.613695895305449, 3.69877241384725, -5.53494116176501, 5.62048638535855, 1.64926285038792, -2.33514498091385, -0.907188472777421, 0.706362095310651, -3.74764612466131, -4.23098383571181, 4.43631907416962, -4.50380121641622, -0.954361345864011, -9.86137210765166, -0.505329037399437, 0.269281953090911, 0.591319064375358, 1.79599192045908, -1.08520791024384, 0.354772932978025, 0.319260753518317, -0.471378905146116, -0.075890410682347, -0.667909264857987, -0.642848415713801, 0.0706001067101182, 0.488409527815439, 0.292344974289491, -0.35322939296682354, 1.2437049904612003]
}
```

Response (`202 Accepted` when queued for asynchronous ML analysis):

```json
{
  "transactionId": "2c8ec16c-3a2d-4d93-b5c1-ef66fcff89b5",
  "status": "PENDING",
  "message": "Transaction accepted for asynchronous analysis."
}
```

If blocked synchronously by the Redis velocity guard, the endpoint returns `200 OK` with `"status": "FRAUD_FLAGGED"` and the velocity failure reason in `"message"`.

### 5) Role CRUD (seeded admin only)

- `POST /api/roles`
- `GET /api/roles`
- `GET /api/roles/{id}`
- `PUT /api/roles/{id}`
- `DELETE /api/roles/{id}`

Example create payload:

```json
{
  "name": "RISK_REVIEWER",
  "description": "Can review flagged transactions",
  "active": true
}
```

### Local URLs

- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI Spec: `http://localhost:8080/api-docs`
- Jaeger Tracing UI: `http://localhost:16686`
- Prometheus: `http://localhost:9090`
- Grafana: `http://localhost:3000`
- MLflow Registry: `http://localhost:5000`

## Manual Test Script

Send 20 sample transactions against the analyze endpoint:

- 5 normal transactions
- 10 high-frequency transactions (same card number, to trigger the Velocity Guard)
- 5 high-amount transactions (to exercise ML scoring paths)

The script authenticates first and sends Bearer JWT requests using values from `sentinal_ml/.env` (`BACKEND_BASE_URL`, `BACKEND_LOGIN_PATH`, `BACKEND_ANALYZE_PATH`, `BACKEND_USERNAME`, `BACKEND_PASSWORD`):

```bash
cd sentinal_ml
uv run python tests/fire_transactions.py
```

## Configuration

### Backend (`sentinal_backend`)

Configured via `sentinal_backend/src/main/resources/application.properties` or environment variables:

- **Database:** `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`
- **Kafka:** `KAFKA_BOOTSTRAP_SERVERS`
- **Redis:** `REDIS_HOST`, `REDIS_PORT`
- **Security & Auth Rate Limiting:** `JWT_SECRET`, `ADMIN_USERNAME`, `ADMIN_PASSWORD` *(replace all default secrets before deploying)*, `AUTH_RATE_LIMIT_ENABLED` (`true`), `AUTH_RATE_LIMIT_LOGIN_MAX` (`10`), `AUTH_RATE_LIMIT_LOGIN_USER_MAX` (`20`), `AUTH_RATE_LIMIT_LOGIN_WINDOW_SECONDS` (`60`), `AUTH_RATE_LIMIT_REFRESH_MAX` (`20`), `AUTH_RATE_LIMIT_REFRESH_WINDOW_SECONDS` (`60`), `AUTH_RATE_LIMIT_TRUST_FORWARDED_FOR` (`false`), `AUTH_RATE_LIMIT_FAIL_CLOSED` (`false`)
- **Outbox & ShedLock:** `OUTBOX_BATCH_SIZE` (`50`), `OUTBOX_MAX_RETRIES` (`5`), `OUTBOX_KAFKA_SEND_TIMEOUT_SECONDS` (`5`), `OUTBOX_RETENTION_DAYS` (`7`)
- **Velocity & Circuit Breaker:** `velocity.limit.*`, `resilience4j.circuitbreaker.*`
- **Tracing:** `management.otlp.tracing.endpoint` (default `http://127.0.0.1:4318/v1/traces`)

### ML Worker (`sentinal_ml`)

Copy `sentinal_ml/.env.example` to `sentinal_ml/.env`:

```bash
PROJECT_NAME='Project Sentinal AI'
LOG_LEVEL=INFO
LOG_FORMAT=json
KAFKA_BOOTSTRAP_SERVERS=localhost:9092
KAFKA_TRANSACTIONS_TOPIC=transactions
KAFKA_TRANSACTIONS_DLT_TOPIC=transactions.DLT
KAFKA_RESULTS_TOPIC=fraud_results
KAFKA_CONSUMER_GROUP_ID=sentinal-group
HEALTH_SERVER_HOST=0.0.0.0
HEALTH_SERVER_PORT=8000
BACKEND_BASE_URL=http://localhost:8080
BACKEND_LOGIN_PATH=/api/auth/login
BACKEND_ANALYZE_PATH=/api/transactions/analyze
BACKEND_USERNAME=admin
BACKEND_PASSWORD=change-me-admin

# MLflow & Tracing
MLFLOW_TRACKING_URI=http://localhost:5000
MLFLOW_MODEL_NAME=Sentinal_Fraud_Model
MODEL_STAGE=Production
MODEL_LOAD_MAX_RETRIES=10
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318/v1/traces
```

## Continuous Integration & Testing

This project uses **GitHub Actions** (`.github/workflows/backend-ci.yml`) on every push and pull request to `main`:

1. Provisions `ubuntu-latest` with Java 21 (Temurin) and Maven.
2. Uses **Testcontainers** to spin up isolated **PostgreSQL, Redis, and Kafka** containers.
3. Executes `mvn clean verify` (Liquibase migrations, unit tests, and integration tests) against the ephemeral stack.

*To run backend integration tests locally, ensure Docker is running on your host machine.*

## Observability

- **Backend metrics:** `GET /actuator/prometheus` (scraped via `prometheus.yml`)
- **ML Worker probes & metrics:** `GET /metrics`, `GET /health`, `GET /health/live`, `GET /health/ready` on port `8000` (configurable via `HEALTH_SERVER_HOST` / `HEALTH_SERVER_PORT`)
- **Grafana default local login:** `admin / admin`
- **Distributed tracing:** Jaeger UI at `http://localhost:16686` (W3C `traceparent` propagated across HTTP -> Outbox -> Kafka -> Python ML Worker -> Kafka)
- **Key custom metrics (Backend):**
  - `sentinal_security_forbidden_total` (paired with `SECURITY_AUDIT 403` log entries)
  - `sentinal_transactions_processed_total` (`status=approved|fraud`)
  - `sentinal_outbox_events_processed_total`
  - `sentinal_outbox_events_failed_total` (`reason=max_retries_exceeded|missing_transaction`)
  - `sentinal_kafka_dlt_messages_total` (`original_topic`, `exception`)
  - `sentinal_velocity_checks_total` (`outcome=allowed|exceeded|bypassed`)
  - `sentinal_auth_rate_limit_checks_total` (`endpoint=login|refresh`, `outcome=allowed|blocked|bypassed`)
  - `sentinal_auth_refresh_tokens_cleaned_total`
- **Key custom metrics (ML Worker):**
  - `sentinal_ml_messages_consumed_total` (`status=valid|invalid`)
  - `sentinal_ml_predictions_total` (`prediction=fraud|legitimate`)
  - `sentinal_ml_dlt_messages_total` (`reason=empty_payload|invalid_utf8|invalid_json|invalid_schema`)
  - `sentinal_ml_batch_inference_duration_seconds` & `sentinal_ml_batch_size`
  - `sentinal_ml_errors_total` (`stage=model_load|kafka_connect|inference|kafka_produce|kafka_commit|worker_loop`)
  - `sentinal_ml_model_loaded` & `sentinal_ml_worker_up`

## Contributing

Contributions, issues, and feature requests are welcome.

Please read [CONTRIBUTING.md](./CONTRIBUTING.md) before opening a PR.

## Changelog

See [CHANGELOG.md](./CHANGELOG.md) for notable changes and release history.

## Roadmap

- Productionize active learning cycle on real-time fraud data.
- **Enterprise Scaling:** Replace the scheduler-based Transactional Outbox poller with Change Data Capture (Debezium + Kafka Connect) to eliminate database polling entirely.

## License

Distributed under the MIT License. See [LICENSE](./LICENSE) for details.
