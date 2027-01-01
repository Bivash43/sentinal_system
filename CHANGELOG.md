# Changelog

All notable changes to this project will be documented in this file.

The format is inspired by [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project aims to follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- Added Liquibase changeset `006-refresh-token-security.yaml` clearing legacy plaintext refresh tokens, renaming `refresh_tokens.token` to `token_hash` (`VARCHAR(64)` unique), and indexing `expiry_date` and `user_id`.
- Added `IssuedRefreshToken`, `RefreshTokenException`, `RateLimitExceededException`, `RateLimitUnavailableException`, `AuthExceptionHandler`, and hourly ShedLock-guarded `RefreshTokenCleanupScheduler` (`sentinal.auth.refresh.tokens.cleaned`).
- Added atomic, self-healing Redis Lua rate limiting (`scripts/auth-rate-limit.lua`, `RedisAuthRateLimitCounter`, `AuthRateLimitService`) for `POST /api/auth/login` (per-IP and per-hashed-username) and `POST /api/auth/refresh` (per-IP) returning `429 Too Many Requests` with `Retry-After`, protected by the `redis-auth-rate-limit` Resilience4j circuit breaker and `sentinal.auth.rate_limit.checks` counter.
- Added unit tests (`JwtAuthenticationFilterTest`, `RefreshTokenServiceTest`, `AuthRateLimitServiceTest`) and real Testcontainers integration tests (`AuthLifecycleIntegrationTest`) covering SHA-256 refresh token hashing, disabled/deleted account enforcement, committed revocation/expiry deletion, single-winner concurrent rotation, and Redis rate limiting.
- Added explicit 32-partition `transactions.DLT` `NewTopic` provisioning in `KafkaConfig` and subscribed `DeadLetterConsumer` to both `fraud_results.DLT` and `transactions.DLT` with safe UTF-8 vs. binary DLT header decoding.
- Added Week 1 end-to-end Testcontainers pipeline integration tests (`Week1PipelineIntegrationTest`) verifying 32-partition topic provisioning, Redis Lua velocity checks, Transactional Outbox Kafka relay, Java-to-ML wire contracts, idempotent `FraudResultConsumer` persistence, and dual-DLT poison-pill routing, plus Option A cleanup and wire-contract unit tests in `sentinal_ml/tests/test_worker_resilience.py`.
- Added structured JSON logging (`src/core/logging_config.py`) and bounded-label Prometheus metrics (`src/core/metrics.py`) for the `sentinal_ml` worker, declaring `prometheus-client==0.27.0` directly in `sentinal_ml/pyproject.toml`.
- Added lightweight stdlib HTTP server (`src/services/health_server.py`) exposing `/metrics`, `/health`, `/health/live`, and `/health/ready` probes on the ML worker with thread-safe readiness state.
- Added strict per-message UTF-8/JSON/schema validation and dead-letter routing to `transactions.DLT` with Spring-aligned `kafka_dlt-*` metadata headers in `src/services/kafka_consumer.py`.
- Added `SIGTERM`/`SIGINT` graceful shutdown orchestration in `src/worker.py` covering in-flight batch completion, Kafka producer flush/close, Kafka consumer leave-group close, HTTP probe server shutdown, and OpenTelemetry `TracerProvider.shutdown()`.
- Added unit tests (`sentinal_ml/tests/test_worker_resilience.py`) covering payload validation, `transactions.DLT` routing, lazy/retried MLflow loading, failed-batch offset rewind, `/metrics` & `/health` probes, and graceful shutdown.
- Added atomic self-healing Redis Lua script (`scripts/velocity-check.lua`) and bounded-tag Micrometer counter `sentinal.velocity.checks` (`outcome=allowed|exceeded|bypassed`) in `VelocityService`.
- Added `VelocityServiceIntegrationTest` covering real Redis atomic TTL enforcement, orphaned-key TTL self-healing, Spring AOP proxying, Resilience4j Spring Boot 4 health/metrics auto-configuration, and `OPEN`-circuit fallback behavior.
- Added typed `FraudResultEvent` DTO for Kafka `fraud_results` deserialization with unknown-property tolerance.
- Added Liquibase changeset `005-transaction-optimistic-locking.yaml` and JPA `@Version` field on `Transaction` to guard concurrent fraud-result updates.
- Added explicit 32-partition `fraud_results.DLT` `NewTopic` and a dedicated `dltKafkaListenerContainerFactory` (`ByteArrayDeserializer`, zero-retry non-republishing error handler) in `KafkaConfig`.
- Added bounded-tag Micrometer counter `sentinal.kafka.dlt.messages` (`original_topic`, `exception`) in `DeadLetterConsumer` along with safe payload truncation and typed DLT header decoding.
- Added unit tests (`FraudResultConsumerTest`, `DeadLetterConsumerTest`) covering payload validation, idempotency, optimistic-lock metric safety, wire-contract deserialization, and malformed poison-pill handling.
- Added `sentinal_ml/.dockerignore` to exclude local `.venv`, `.env`, training data, and artifacts from Docker build contexts.
- Added `ruff` and `mypy` development tooling to `sentinal_ml/pyproject.toml`.
- Added Liquibase changeset `004-outbox-reliability.yaml` evolving `outbox_events` with `status` (`PENDING`/`PROCESSED`/`FAILED`), `retry_count`, `last_error`, `processed_at`, and composite polling/cleanup indexes.
- Added Micrometer counters (`sentinal.outbox.events.processed`, `sentinal.outbox.events.failed`) and hourly ShedLock-guarded JPQL bulk cleanup for aged processed outbox events.
- Added unit tests (`OutboxSchedulerTest`, `TransactionProducerTest`) covering broker ACK confirmation, retry caps, missing transactions, timeout handling, and retention cleanup.
- Refactored project folder structure to a Domain-Driven (Package-by-Feature) layout for the Java backend and a standardized production layout (`src/` and `training/`) for the Python ML worker.
- Integrated Jaeger all-in-one distributed tracing observability stack within local orchestration to track W3C traceparents.
- Configured native OpenTelemetry Spans across Kafka boundaries using explicitly instantiated Micrometer Propagating Senders to enforce Jaeger System Architecture linkages.
- Expanded `.gitignore` with comprehensive exclusions for standard IDEs, Java/Maven build artifacts, and Python cache directories to keep version control clean.
- Created root-level `.env.example` as a template for securely injecting production environment variables.
- Integrated ShedLock distributed locking mechanism to prevent `OutboxScheduler` race conditions across horizontally scaled Spring Boot instances.
- Configured programmatic Kafka `NewTopic` beans overriding Spring Boot's internal partition defaults to enforce 32 parallel partitions.
- Transitioned AI Inference processing to evaluate fully-scaled 2D matrices across batched transactions seamlessly.
- Open-source style README with badges and contributor-facing sections.
- `CONTRIBUTING.md` to standardize contribution workflow.
- `CHANGELOG.md` to track release history.
- `sentinal_ml/tests/fire_transactions.py` script for sending mixed transaction loads (normal, velocity stress, high amount) to the analyze API.
- `VelocityServiceTest` with Mockito coverage for velocity-limit exceed path using mocked `StringRedisTemplate`.
- JWT authentication with `POST /api/auth/login`.
- DB-backed users (`app_users`) with RBAC-enabled user CRUD APIs.
- Seeded bootstrap admin creation on startup via `app.security.bootstrap-admin.*`.
- Role module (`app_roles`) with CRUD APIs and default role seeding (`ADMIN`, `ANALYST`, `VIEWER`).
- Seeded-admin-only guard for role CRUD operations.
- Forbidden security audit service with structured `SECURITY_AUDIT 403` log entries.
- 403 Prometheus metric counter (`sentinal.security.forbidden`).
- Request/response DTO split into `dto/request` and `dto/response`.
- `TransactionResponse` DTO for typed analyze API responses.
- Swagger/OpenAPI bearer security scheme so JWT authorize is available in Swagger UI.
- Auth-enabled ML transaction script flow (`fire_transactions.py`) that logs in first and sends Bearer tokens.
- DB-backed JWT refresh token rotation API (`POST /api/auth/refresh`) and token revocation (`POST /api/auth/logout`).
- Reduced JWT access token expiry to 15 minutes for heightened security, backed by a 7-day refresh token.
- Explicit endpoint exception exposure for `/error` path to prevent 401 masking of internal errors.
- Integrated Liquibase schema versioning to safely create and track database changes without relying on automatic DDL generation.
- Created programmatic `LiquibaseConfig` enforcing Liquibase schema execution prior to Hibernate data validations.
- Explicit foreign keys applied natively in PostgreSQL for relationships spanning users, refresh tokens, and transactions.
- Configured Kafka Dead Letter Queue (DLQ) with 3 retries and a fallback topic (`.DLT`).
- Added `DeadLetterConsumer` to safely audit perpetually failing Kafka messages.
- Implemented Transactional Outbox Pattern to guarantee at-least-once Kafka message delivery and safeguard against partial application crashes.
- Re-architected `FraudResultConsumer` with strict idempotency checks to safely ignore duplicate AI responses.
- Integrated Resilience4j Circuit Breaker dynamically preventing Redis connection bottlenecks by falling back natively to ML Worker inference.
- Added API and Web/Security layer test coverage for `AuthController` and `TransactionController` to validate JWTs and RBAC logic.
- Integrated `Testcontainers` for infrastructure-independent complete end-to-end integration testing.
- Added GitHub Actions workflow (`backend-ci.yml`) for automated Continuous Integration on push and pull requests to `main`.
- Integrated MLflow Tracking Server into local Docker Compose orchestration mapped deeply via relative volume networking.
- Refactored local Jupyter notebook training concepts into a formalized `train.py` pipeline wrapping XGBoost inside MLflow Autologging.
- Dynamically integrated MLflow Model Registry via the inference worker (`predictor.py`) bypassing static binary file reads entirely.

### Changed
- Hardened `RefreshTokenService` and `AuthController` to generate 256-bit `SecureRandom` refresh tokens, persist only SHA-256 hex digests, perform atomic single-transaction rotation using `PESSIMISTIC_WRITE` (`SELECT ... FOR UPDATE`), commit expired/disabled token deletions via `noRollbackFor = RefreshTokenException.class`, and revoke active refresh tokens immediately when `UserService.update` disables an account.
- Cleaned up remaining Python import and lint hygiene (`sentinal_ml/tests/fire_transactions.py`, `sentinal_ml/training/core/config.py`, `sentinal_ml/training/scripts/train.py`) so `uv run ruff check .` and `uv run mypy .` pass globally across `sentinal_ml`, and updated `README.md` and `CONTRIBUTING.md` with `uv` workflows and global quality check commands.
- Refactored `FraudPredictor` (`sentinal_ml/src/services/predictor.py`) to load MLflow models lazily and thread-safely with bounded exponential backoff retries (interruptible on shutdown), defaulting `MODEL_STAGE` to `Production` in `sentinal_ml/src/core/config.py` and `sentinal_ml/.env.example`.
- Hardened `sentinal_ml/src/services/kafka_consumer.py` to consume/produce raw bytes with `acks="all"` and broker-ACK `FutureRecordMetadata.get()` verification before committing offsets, parse comma-separated `KAFKA_BOOTSTRAP_SERVERS`, and handle `CommitFailedError` without crashing.
- Aligned Resilience4j and AOP dependencies with Spring Boot 4.0.3 in `pom.xml` (`resilience4j-spring-boot4:2.4.0` and BOM-managed `spring-boot-starter-aspectj`) and enabled the Resilience4j circuit breaker Actuator health indicator in `application.properties`.
- Updated `POST /api/transactions/analyze` in `TransactionController` to return `202 Accepted` for asynchronously queued `PENDING` transactions and `200 OK` with the actual failure reason for synchronous terminal outcomes (such as velocity-flagged transactions).
- Switched `AbstractIntegrationTest` to parallel singleton Testcontainers (`Startables.deepStart`) so cached Spring `ApplicationContext` instances never reuse stopped container ports across test classes.
- Refactored `FraudResultConsumer` from raw `Map<String, Object>` casting to validated `FraudResultEvent` consumption inside a `@Transactional` boundary with `saveAndFlush` and post-flush `sentinal.transactions.processed` metric recording.
- Marked `IllegalArgumentException` non-retryable on Kafka's `DefaultErrorHandler` so invalid payloads route directly to `fraud_results.DLT`.
- Migrated `sentinal_ml` Python dependency management and Docker builds from `pip`/`requirements.txt` to `uv` (`pyproject.toml` + `uv.lock`), pinning `setuptools<81` for `mlflow==2.10.2` compatibility.
- Updated `README.md` with `uv` setup, `ruff`/`mypy` commands, Jaeger tracing details, outbox environment variables, and corrected Prometheus metric names.
- Optimized `JwtService` by caching the HMAC `SecretKey` during initialization to eliminate repetitive Base64 decoding on every authenticated request.
- Eliminated redundant database queries during user authentication and token refresh by implementing a custom `AppUserDetails` wrapper.
- Optimized `RefreshTokenService` logout flow with a custom JPQL query to delete tokens by username, bypassing the need to fetch the `AppUser` entity.
- Parameterized backend security credentials and infrastructure endpoints in `application.properties` and `docker-compose.yml` to rely on robust OS-level environment variables for production deployment.
- Re-architected `Sentinal AI Worker` core orchestration from a synchronous loop to resilient chronological micro-batching using `KafkaConsumer.poll()`.
- Updated `TransactionProducer` serialization mapping deterministic `cardNumber` keys to assure synchronized chronological evaluations across partitions.
- Updated project documentation for portfolio presentation.
- Updated `README.md` with a manual transaction test script section.
- Updated `docker-compose.yml` to add Kafka healthchecks and health-gated service startup for `ai-worker`.
- Added Redis container healthcheck to improve local infrastructure startup resilience.
- Removed obsolete Compose `version` key.
- Migrated backend security from basic in-memory credentials to JWT + database user details service.
- Hardened persistence properties preventing unstructured schema modifications: `spring.jpa.hibernate.ddl-auto` mapped to `validate`.
- Updated API response shape for `POST /api/transactions/analyze` to return structured JSON.
- Expanded README and contributor docs with authentication, RBAC, role CRUD, and audit coverage.
- Updated ML env/config with backend auth settings and aligned script execution from both repo root and `sentinal_ml` directory.
- Migrated MLflow from local SQLite storage to a robust, scalable PostgreSQL-backed remote environment.
- Configured dynamic environment-based model staging (`MODEL_STAGE`) and decoupled hardcoded configurations.

### Removed
- Removed the unused, broken FastAPI HTTP layer (`sentinal_ml/src/main.py`, `sentinal_ml/src/api/`) and pruned `fastapi`, `prometheus-fastapi-instrumentator`, and `pydantic` (9 packages total including `starlette`, `pydantic-core`, and `anyio`) from `sentinal_ml/pyproject.toml` and `sentinal_ml/uv.lock`, standardizing `sentinal_ml` strictly as a Kafka worker with lightweight stdlib `/metrics` and `/health` probes.

### Fixed
- Fixed `JwtAuthenticationFilter` to reject disabled, locked, or expired accounts and catch `UsernameNotFoundException` / `JwtException` cleanly so deleted or disabled users receive `401 Unauthorized` instead of passing through or throwing `500 Internal Server Error`.
- Fixed `POST /api/auth/refresh` returning `500` on expired refresh tokens and allowing disabled users to keep minting new JWTs by returning structured `401 Unauthorized` on unknown/expired tokens and `403 Forbidden` (with immediate token revocation and `SECURITY_AUDIT` logging) for disabled accounts.
- Fixed Spring Kafka 4.0 `DeadLetterPublishingRecoverer` DLT topic mismatch in `KafkaConfig` by explicitly pinning the destination resolver to `<topic>.DLT` (preserving partition), preventing `fraud_results` poison pills from being silently misrouted to Spring Kafka 4's default `-dlt` suffix (`fraud_results-dlt`).
- Fixed ML worker poison-pill crash loops caused by eager `KafkaConsumer` JSON deserialization inside `poll()`, unsafe header decoding on null/binary headers, uncommitted all-DLT batches, and silent message loss when a failed batch did not rewind (`seek`) consumer offsets.
- Fixed import-time MLflow startup crashes in `sentinal_ml` when MLflow was still initializing by removing eager model loading at module import.
- Fixed non-atomic `INCR` + `EXPIRE` race condition in `VelocityService` that could leave card velocity keys without a TTL (`TTL = -1`) on partial failures, permanently flagging affected cards; masked card numbers and distinguished `OPEN`-circuit vs live Redis errors in fallback logs.
- Activated `ErrorHandlingDeserializer` for Kafka consumer keys and values in `application.properties`, restricted `spring.json.trusted.packages` to `com.example.sentinal_backend.transaction.dto.event`, and disabled untrusted type headers (`spring.json.use.type.headers=false`) to eliminate poison-pill deserialization death loops.
- Hardened GitHub Actions `Backend CI` against transient Docker Hub `401` and Maven Central `429` failures by configuring `TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX=mirror.gcr.io/` and a 3-attempt Maven dependency pre-warm step.
- Fixed Testcontainers compatibility with newer Docker Engine versions (API >= 1.40 / Docker 29+) in local runs and GitHub Actions CI by setting `api.version=1.44` in `src/test/resources/docker-java.properties`.
- Fixed potential outbox message loss by making `TransactionProducer.sendForAnalysis` await Kafka broker acknowledgment (`acks=all` with bounded timeout) before `OutboxScheduler` marks events as `PROCESSED`.
- Prevented unbounded outbox polling and poison-pill head-of-line blocking with bounded batch sizes, retry caps (`FAILED` terminal state), and a 2-minute ShedLock window.
- Decoupled and conditionally disabled Spring scheduling in integration tests to prevent connection timeouts and JVM shutdown hangs.
- Fixed `AuthControllerTest` `ClassCastException` by using `AppUserDetails` as the authenticated mock principal.
- Fixed CI failure by ensuring `TracingContextTest` extends `AbstractIntegrationTest` to correctly instantiate Testcontainers databases.
- Fixed `DEFAULT_MODEL_PATH` in config to resolve to correct models directory.
- Fixed `ModuleNotFoundError` in transaction simulation script by correcting import from legacy `app` to `src` package.

## [0.1.0] - 2026-03-29

### Added

- Initial distributed fraud orchestration platform:
  - Spring Boot backend
  - Kafka messaging
  - Python ML worker
  - PostgreSQL and Redis integration
  - Prometheus and Grafana monitoring
