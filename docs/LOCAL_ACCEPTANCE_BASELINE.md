# ORYNX Local Acceptance Baseline & Engineering Handover

## 1. Acceptance Date

- **Date:** `2026-12-23`
- **Baseline type:** Post-acceptance freeze (local Docker Desktop Kubernetes only; not staging or production).

## 2. Environment & Kubernetes Context

| Item | Value | Classification |
| :--- | :--- | :--- |
| Repository | `D:\Full Stack\Project\OrynX` | Verified fact |
| Kubernetes context | `docker-desktop` | Verified fact |
| Namespace | `orynx` | Verified fact |
| Node | `docker-desktop` (`Ready`, `control-plane`, `v1.36.1`, `docker://29.8.1`, `6.18.58.1-microsoft-standard-WSL2 (amd64)`) | Verified fact |
| Browser frontend URL | `http://localhost:3001` (port-forward to `svc/frontend:3000`) | Verified fact |
| Browser gateway URL | `http://localhost:8081` (port-forward to `svc/gateway-service:8080`) | Verified fact |
| Host RAM snapshot | `1384 MB` free / `14188 MB` total | Verified fact |
| Docker Compose stack | Stopped intentionally to free host RAM | Verified fact |

## 3. Architecture Components Verified

All eight application deployments and three stateful infrastructure components are deployed in namespace `orynx`:

- **Application services:** `auth-service`, `execution-service`, `frontend`, `gateway-service`, `memory-service`, `orchestrator-service`, `planning-service`, `realtime-service`.
- **Stateful infrastructure:** `postgres-0` (PostgreSQL), `redis-0` (Redis), `kafka-0` (Apache Kafka `3.7.0`, KRaft single-broker).
- **Persistent storage (`hostpath` StorageClass):**
  - `kafka-data-kafka-0` (`5Gi`, `Bound`)
  - `postgres-data-postgres-0` (`5Gi`, `Bound`)
  - `redis-data-redis-0` (`2Gi`, `Bound`)
- **Kubernetes Secrets (names only; values redacted):** 7 `Opaque` Secrets present:
  - `auth-service-secret`
  - `execution-service-secret`
  - `memory-service-secret`
  - `orchestrator-service-secret`
  - `orynx-db-secret`
  - `planning-service-secret`
  - `postgres-secret`

## 4. Browser Acceptance Evidence (Verified Facts)

Real headless Chrome CDP acceptance run against `http://localhost:3001` -> `http://localhost:8081`:

- **Login & navigation:** `AFTER_LOGIN` navigated to `/workspace` (`"Orchestration Control Plane"`).
- **Reload persistence:** `AFTER_RELOAD` remained on `/workspace` (`textLen=810`).
- **Workflow detail:** `WF_DETAIL` loaded `/workflows/10` (`green-dag-20261222191223`).
- **Live execution update:** `EXEC_ID=9` rendered `COMPLETED` in the UI without page reload (`hasCompleted: true`).
- **Workflow list:** `WORKFLOWS_PAGE` listed `green-dag-` (`hasWf: true`).
- **Workflow designer:** `DESIGNER_PAGE` loaded (`"Untitled Workflow Draft"`, `textLen=537`).
- **Network & console metrics:**
  - `HITS_8080: 0`
  - `HITS_8081: 56`
  - `API_FAILS: []`
  - `CONSOLE_ERRORS: []`
  - `WS_LOG_COUNT: 22` (`WS_HANDSHAKE 101`, STOMP `CONNECTED`, live `MESSAGE` frames)

## 5. Current Deployed Image Digests (Live Deployments)

All references below are verified live from the `docker-desktop` cluster (`orynx` namespace, all `1/1` Ready):

| Deployment | Deployed Image Reference |
| :--- | :--- |
| `auth-service` | `orynx-auth-service@sha256:16980c56abd95024a1e390953b5d17be3038d8a40c0d74a2ffd34e50a5ae4765` |
| `execution-service` | `orynx-execution-service@sha256:47d029cea432b109b3570242ddcede97da1bee5d5be30e6d0633f9bcf6d9011f` |
| `frontend` | `orynx-frontend@sha256:644816e3e9020bd47f8ce05a25191f0a4fdeee0612bff903409be423149fe8da` |
| `gateway-service` | `orynx-gateway-service@sha256:0c4739616a912eeb4c09ca7b11027fab2cb9f386373aa91f14a5c8726f15a77e` |
| `memory-service` | `orynx-memory-service@sha256:bd02d02172871d534857a4f2ab0ed697b026cff6ee58bbdac5cc64a87f58e36f` |
| `orchestrator-service` | `orynx-orchestrator-service@sha256:3ea2b0c002db394d3fb6f1971f62b377353bbbeaa2a3ce9b936d3f11acdd9004` |
| `planning-service` | `orynx-planning-service@sha256:b4c3de58243fd1f0ddf6ed7f96f542496781eb670d404039986cc9c0f1a5560f` |
| `realtime-service` | `orynx-realtime-service@sha256:35b5d2311f65c71b34f06e0bebca529f3a158d5c6b9ba82209eb6782485c103a` |

## 6. Kubernetes Health Summary

- **Pods:** `11/11` `Running` and `READY=True`.
- **Deployments:** `8/8` `1/1` Ready.
- **PVCs:** `3/3` `Bound` (`hostpath`, age `110m` at snapshot).
- **Pod restart counts (snapshot):**

| Pod | Restarts | Notes |
| :--- | :---: | :--- |
| `auth-service` | 1 | Historical cold-boot restart |
| `execution-service` | 3 | Historical cold-boot restarts (`exitCode=143` while `postgres-0`/Flyway initialized) |
| `frontend` | 0 | Clean rollout |
| `gateway-service` | 0 | Clean rollout |
| `kafka-0` | 1 | Historical restart prior to TCP probe switch |
| `memory-service` | 2 | Historical cold-boot restarts |
| `orchestrator-service` | 0 | Clean rollout |
| `planning-service` | 1 | Historical cold-boot restart |
| `postgres-0` | 1 | Historical restart |
| `realtime-service` | 0 | Clean rollout |
| `redis-0` | 1 | Historical restart |

## 7. Authentication, CORS, WebSocket & Infrastructure Fixes

Verified fixes incorporated in this baseline:

- **Frontend build-time API/WS URLs:** Rebuilt `frontend` with `--build-arg NEXT_PUBLIC_API_BASE_URL=http://localhost:8081 --build-arg NEXT_PUBLIC_WS_BASE_URL=http://localhost:8081` so browser requests target the Kubernetes gateway port-forward (`8081`) rather than `8080`.
- **Gateway / Orchestrator / Realtime allowed origins:** Updated `infra/kubernetes/overlays/docker-desktop/patches/configmaps.yaml` to include `http://localhost:3001,http://127.0.0.1:3001` in `gateway-service-config`, `orchestrator-service-config`, and `realtime-service-config`.
- **Orchestrator `CorsConfig`:** Updated `services/orchestrator-service/src/main/java/com/orynx/orchestrator/common/config/CorsConfig.java` to read `${orynx.cors.allowed-origins:${ORYNX_CORS_ALLOWED_ORIGINS:http://localhost:3000,http://127.0.0.1:3000}}` instead of hardcoding port `3000`. Added `CorsConfigTest.java`.
- **Orchestrator HTTP media-type errors:** Updated `GlobalExceptionHandler.java` to return `415`/`405`/`406` instead of `500` on missing/unsupported media types. Verified with `GlobalExceptionHandlerMediaTypeTest.java` (`4/4` PASS) and live gateway checks.
- **Realtime Redis fanout registration:** Removed premature `@ConditionalOnBean(RedisConnectionFactory.class)` from `services/realtime-service/src/main/java/com/orynx/realtime/config/RedisFanoutConfig.java` so `RedisMessageListenerContainer` registers reliably (`PUBSUB NUMSUB` `0` -> `1`). Added `RedisFanoutConfigRegistrationTest.java` (`20/20` `realtime-service` tests PASS).
- **Kafka probe stability:** Replaced JVM-spawning `kafka-broker-api-versions.sh` exec probes (`~12.19s` vs `10s` timeout) with native `tcpSocket: kafka` in `infra/kubernetes/20-infrastructure/kafka.yaml`.
- **Local Secret provisioning idempotency:** Updated `scripts/ops/provision-local-secrets.ps1` to reuse matching existing Secrets (`SECRET_REUSED`) instead of failing on re-runs, while refusing silent overwrites.

## 8. JWKS Cold-Start Observation & Recommendation

- **Historical observation:** Immediately after `orchestrator-service` restarted (`19:09:45`), its cold JWKS cache briefly logged `Unknown JWT kid: orynx-key-1`, causing transient `401` responses on `/analytics`, `/performance*`, and `/human-waits`. The frontend reacted by calling `clearStoredAuthToken()` and redirecting to `/login`.
- **Verified outcome:** Once the JWKS cache warmed (`19:11:08`+), all protected endpoints returned `200`, and subsequent full browser acceptance passed with `API_FAILS: []`.
- **Recommendation (not implemented in this freeze):** Add a minimal JWKS cache prewarm step during `orchestrator-service` startup or readiness check (without weakening RS256/JWKS validation or adding fallback keys).

## 9. Cleanup Verification

- **Verified fact:** Query against PostgreSQL for disposable acceptance test users matching `^(e2e|ws|acc|brw|uiok|dbg|corsdbg|final|p401|green).*@orynx\.local$` returned **`0` rows**.
- **Data preservation:** All 3 PVCs remain `Bound`, no database tables were dropped/reset, and no Secrets were printed or modified during this freeze.

## 10. Known Limitations

- **Historical cold-boot restarts:** `execution-service` (3) and `memory-service` (2) show historical restarts from initial cluster startup while PostgreSQL/Flyway initialized (`exitCode=143`). `RedisException: Connection is closed` seen during shutdown was harmless shutdown noise.
- **No ingress/TLS:** Local access uses `kubectl port-forward` (`localhost:3001`, `localhost:8081`), not an ingress controller, DNS hostname, or TLS certificate.
- **Constrained host RAM:** Host had `1384 MB` free RAM at snapshot (`14188 MB` total). Avoid running Docker Compose and Kubernetes builds concurrently.
- **Single-broker Kafka & `hostpath` storage:** Suitable only for local development/acceptance, not HA staging/production.
- **LF/CRLF git warnings:** `git diff --check` exits `0` with LF/CRLF line-ending warnings on overlay YAML files.
- **Uncommitted workspace state:** Overlay config, `CorsConfig.java`, `RedisFanoutConfig.java`, and new tests remain uncommitted by policy (no commits/pushes requested). Also note `infra/scripts/tests/__pycache__/test_docker_desktop_overlay.cpython-314.pyc` is modified in git status.

## 11. Outstanding Staging / Production Acceptance Work (Untested Capabilities)

Not verified in this local baseline:

- External staging/production Kubernetes cluster provisioning, ingress controller, DNS, and TLS certificates.
- External container registry push/pull credentials and immutable image promotion pipeline.
- Live external SaaS OAuth flows and connector writes (Google OAuth, third-party APIs).
- NVIDIA live API credential validation under real staging/production traffic.
- Scheduled trigger firing in real time over long durations.
- Live human-in-the-loop (HITL) approval/rejection end-to-end UI action.
- Controlled task retry/timeout fault injection in the UI.
- High-availability PostgreSQL, Redis, and multi-broker Kafka failover.
- Full JWKS prewarm behavior on `orchestrator-service` cold start.
- Production-target authorization gates and observability/Alertmanager webhook delivery.

## 12. Restoring Docker Compose Environment (Optional)

The Docker Compose stack is intentionally stopped to preserve host RAM for Kubernetes. Do **not** run both stacks on the same ports concurrently.

If you later want to restore Docker Compose:

1. Stop any active Kubernetes `port-forward` sessions occupying local ports `3000`/`3001`/`8080`/`8081`.
2. Start the Compose stack from the repository root:
   ```powershell
   docker compose up -d
   ```
3. To switch back to Kubernetes without losing data:
   ```powershell
   docker compose stop
   ```
   (Never use `docker compose down -v` unless you intend to destroy Compose volumes.)

---

### Test Evidence Summary (Historical / Pre-Freeze)

- `infra/scripts/tests` (Python overlay & safety tests): `22/22 PASS`
- `realtime-service` tests (incl. `RedisFanoutConfigRegistrationTest`): `20/20 PASS`
- `orchestrator-service` `GlobalExceptionHandlerMediaTypeTest`: `4/4 PASS`
- `orchestrator-service` `CorsConfigTest`: `PASS`
- `git diff --check`: exit `0` (LF/CRLF warnings only)
