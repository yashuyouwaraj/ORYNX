# OrynX Step 32 — Database Migration Architecture & Flyway Adoption

## 1. Architecture Overview

OrynX uses **Flyway 11.x** (`flyway-core` + `flyway-database-postgresql`) as the sole authoritative schema migration engine across all three PostgreSQL-backed services, paired with **Hibernate `ddl-auto=validate`** and a read-only PostgreSQL catalog **`SchemaInvariantVerifier`**.

All three services share the `orynx` PostgreSQL 17 database (`public` schema) with strictly disjoint table ownership and isolated Flyway history tables:

| Service | Flyway History Table | Exclusively Owned Tables (DDL) | Read-Only Cross-Service Tables |
| :--- | :--- | :--- | :--- |
| `auth-service` | `flyway_schema_history_auth` | `users` | None |
| `orchestrator-service` | `flyway_schema_history_orchestrator` | `workflows`, `workflow_tasks`, `workflow_task_dependencies`, `workflow_executions`, `execution_events`, `user_secrets` | None |
| `execution-service` | `flyway_schema_history_execution` | `workflow_execution_coordination`, `workflow_task_checkpoints` | `user_secrets` (owned by `orchestrator-service`) |

No service migration may `CREATE`, `ALTER`, or `DROP` a table owned by another service.

## 2. Shared-`public` Adoption Protocol (`baseline-version=0`)

Each service configures:

- `spring.flyway.enabled=${SPRING_FLYWAY_ENABLED:true}`
- `spring.flyway.baseline-on-migrate=${SPRING_FLYWAY_BASELINE_ON_MIGRATE:true}`
- `spring.flyway.baseline-version=0`
- `spring.flyway.validate-on-migrate=true`
- `spring.jpa.hibernate.ddl-auto=${SPRING_JPA_HIBERNATE_DDL_AUTO:validate}`
- `orynx.schema.verify-invariants=${ORYNX_SCHEMA_VERIFY_INVARIANTS:true}`
- `orynx.legacy-migrations.enabled=${ORYNX_LEGACY_MIGRATIONS_ENABLED:false}`

### Why `baseline-version=0` Is Required
In a shared `public` schema, the first service to boot on a fresh database makes `public` non-empty. Using `baseline-version=0` ensures that subsequent services baseline their private history table at `0` and **still execute `V1`** (`1 > 0`). On existing Hibernate-managed databases, each service baselines at `0` and runs its transactional `V1` idempotently (`CREATE TABLE IF NOT EXISTS`, `ADD COLUMN IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS`, atomic `CHECK`/`UNIQUE` constraint convergence) without destroying existing rows.

### Pre-Migration Operator Checklist (Staging / Production)
1. Take a `pg_dump` or PostgreSQL volume snapshot before deploying Step 32.
2. Ensure no duplicate `(user_id, secret_key)` rows exist in `user_secrets` and no invalid status strings exist in `workflows` or `workflow_tasks` (PostgreSQL will fail closed and roll back `V1` if violated).
3. Start services in Compose dependency order (`postgres` -> `auth-service` & `orchestrator-service` -> `execution-service`).
4. For greenfield production deployments once baselined, operators may set `SPRING_FLYWAY_BASELINE_ON_MIGRATE=false`.

## 3. Defense-in-Depth Schema Verification

Because Hibernate 6.6 `ddl-auto=validate` validates tables, columns, and JDBC types but **ignores** `NOT NULL`, unique constraints, `CHECK` constraints, foreign keys, identity generators, and indexes, each service executes a read-only PostgreSQL catalog verifier after Flyway and Hibernate validation:

- `AuthSchemaInvariantVerifier` (`auth-service`)
- `OrchestratorSchemaInvariantVerifier` (`orchestrator-service`)
- `ExecutionSchemaInvariantVerifier` (`execution-service`)

Any drifted or missing invariant aborts startup fail-closed before readiness probes report `UP`.

## 4. Legacy DDL Retirement & Credentials

- All 5 legacy `ApplicationRunner` DDL classes (`DatabaseIndexMigration` x3, `WorkflowStatusConstraintMigration`, `WorkflowOwnershipMigration`) are disabled by default via `orynx.legacy-migrations.enabled=false`.
- The 3 obsolete manual `.sql` files in `orchestrator-service/src/main/resources/db/` have been removed and superseded by `V1__init_orchestrator_schema.sql`.
- Optional `SPRING_FLYWAY_USER` and `SPRING_FLYWAY_PASSWORD` allow separating DDL migration credentials from DML runtime credentials without code changes (defaulting safely to `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD`).
