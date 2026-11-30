# OrynX Step 38 — Live Multi-Container Release Verification & Cross-Service Identity Review

## 1. Isolated Live Release Verification Architecture
- **Overlay**: [docker-compose.release-verify.yml](../docker-compose.release-verify.yml) layers onto `docker-compose.yml` + `docker-compose.multi-execution.yml` with non-colliding host ports (`127.0.0.1:18080` Gateway, `127.0.0.1:13000` Frontend) and a dedicated monitoring subnet (`172.29.38.0/24`).
- **Runner**: [scripts/release/verify-release.ps1](../scripts/release/verify-release.ps1) / [scripts/release/verify-release.sh](../scripts/release/verify-release.sh) runs under a unique project name (`orynx-relverify-<ts>`) with disposable per-run random credentials and tears down ONLY its own containers/networks/volumes (`down -v`), leaving any existing developer stack completely untouched.
- **Verified Phases**:
  1. 10-container startup & health readiness (`postgres`, `redis`, `kafka`, `auth-service`, `orchestrator-service`, `planning-service`, `execution-service`, `execution-service-2`, `gateway-service`, `frontend`).
  2. Step 37 hardened smoke test (`smoke-test.ps1 -AllowLocalhost`).
  3. Security boundary probes (anonymous `401`, `/actuator/env` blocked, `USER` -> `/api/v1/admin/outbox/orchestrator/summary` `403`, Frontend `200`).
  4. End-to-end workflow creation & execution dispatch (`Gateway -> Orchestrator -> Kafka -> Execution`).
  5. Controlled multi-instance failover experiment (`stop execution-service-2` -> dispatch new workflow to surviving `execution-service` -> `start execution-service-2` -> verify healthy recovery).
- **Live Startup Race Discovered & Fixed**: On a fresh cluster startup, `orchestrator-service` (`depends_on: kafka`) subscribed to `workflow-completed` before `execution-service` (`depends_on: orchestrator-service`) ran `ExecutionKafkaTopologyConfig`, causing Kafka to auto-create `workflow-completed` with 1 partition before `execution-service` expanded it to 6 partitions. With the default `metadata.max.age.ms=300000` (5 min), `orchestrator-service` did not discover partitions `1..5` promptly. Setting `spring.kafka.consumer.properties.metadata.max.age.ms=15000` and `spring.kafka.producer.properties.metadata.max.age.ms=15000` in `services/orchestrator-service/src/main/resources/application.properties` resolved this and enabled end-to-end DAG completion in seconds on fresh stacks.

## 2. Testcontainers Conversion (22 Exclusions -> 15 Exclusions)
7 PostgreSQL integration test classes that previously hardcoded `localhost:5439` were converted to isolated `PostgreSQLContainer<>("postgres:17")` (`@Testcontainers(disabledWithoutDocker = true)`) and restored to `.github/workflows/ci.yml`:
1. `AuthDatabaseIndexMigrationPostgreSqlTest` (`auth-service`)
2. `ExecutionCoordinationPostgreSqlTest` (`execution-service`)
3. `DatabaseIndexAndPaginationPostgreSqlTest` (`orchestrator-service`)
4. `WorkflowOwnershipMigrationPostgreSqlTest` (`orchestrator-service`)
5. `WorkflowStatusConstraintMigrationPostgreSqlTest` (`orchestrator-service`)
6. `WorkflowLifecyclePostgreSqlTest` (`orchestrator-service`)
7. `WorkflowSchedulerPostgreSqlTest` (`orchestrator-service`)

### Remaining 15 Exclusions (Documented)
- **Auth (3)**: `AuthServiceApplicationTests`, `ActuatorSecurityTest`, `AuthActuatorOverrideSecurityTest` (full `@SpringBootTest` contexts wired to live `localhost` PostgreSQL/Kafka).
- **Execution (2)**: `ExecutionServiceApplicationTests`, `ExecutionActuatorOverrideSecurityTest` (full `@SpringBootTest` contexts wired to live `localhost` PostgreSQL/Kafka/Redis).
- **Orchestrator (10)**: `OrchestratorServiceApplicationTests`, `OrchestratorActuatorOverrideSecurityTest`, `DatabaseIndexAndPaginationSpringPostgreSqlTest`, `WebSocketStompIntegrationTest`, `WorkflowExecutionPausedConsumerUnitTest`, `WorkflowExecutionPausedIntegrationTest`, `OrchestratorKafkaIntegrationTest`, `AnalyticsAndPerformanceAuthorizationPostgreSqlTest`, `DistributedLockIntegrationTest`, `WorkflowAdmissionIntegrationTest` (full Spring/Kafka/Redis/STOMP multi-broker contexts).

## 3. Cross-Service Identity & JWT Architecture Decision (HS256 vs RS256/JWKS)
- **Current State (Verified)**: All 4 verifying services (`auth-service`, `gateway-service`, `orchestrator-service`, `execution-service`) enforce `>= 256-bit` signing secrets, exact `HS256` algorithm verification (blocking `alg=none` and algorithm confusion), mandatory `exp` claim, `0s` default clock skew, `jti` issuance, `iss`/`aud` mismatch rejection, and fail-closed PostgreSQL revocation (`jti` + `tokens_valid_after` with email fallback) in `auth-service`.
- **Decision for Step 38**: Retain hardened `HS256` rather than introducing a partial or risky asymmetric key rollout during release verification. An incomplete RS256 implementation without hardened KMS/Vault key storage, multi-key `kid` JWKS rotation, and zero-downgrade verification would add operational risk without solving stateless revocation latency.
- **Recommended Step 39 Blueprint**:
  1. Add `RS256` keypair + `kid` header + `GET /.well-known/jwks.json` in `auth-service` (strict algorithm pinning, zero HS256 downgrade fallback).
  2. Add bounded-TTL JWKS cache in `gateway-service`, `orchestrator-service`, and `execution-service` with fail-closed behavior on unknown `kid`.
  3. Add Redis-backed revocation pub/sub or short-TTL revocation cache in `gateway-service` for sub-second cross-service logout/revocation propagation.
