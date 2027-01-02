# ORYNX Phase 3.9.7 — Real Java-to-Python Embedding Integration Verification

> **Status:** Real Java `LocalEmbeddingProvider` → HTTP → Python FastAPI → ONNX Runtime CPU (`intfloat/multilingual-e5-small`) integration verified over internal Docker network `orynx_orynx-backend`. Zero other ORYNX services started, zero host ports published, zero external/paid API calls, semantic memory remains disabled.

---

## A. Executive Summary

The real Java-to-Python embedding integration gap left open by Phase 3.9.6 (`REAL JAVA-TO-PYTHON HTTP INTEGRATION DEFERRED`) is now closed. Using the actual `LocalEmbeddingProvider` and `RoutingEmbeddingProvider` classes compiled from `services/memory-service` and run inside an isolated temporary Java 21 container (`orynx-java-embed-it`) on `orynx_orynx-backend`, all **6/6 real HTTP integration tests** passed against the live hardened `orynx-local-embedding-service-1` container (`intfloat/multilingual-e5-small` INT8 ONNX CPU).

During the first live run, container logs revealed a real HTTP protocol mismatch: JDK `HttpClient` defaulted to HTTP/2 and sent `Upgrade: h2c` headers on every request, causing Uvicorn to emit `WARNING: Unsupported upgrade request` / WebSocket library warnings (38 warning lines for 20 requests). Applied a 1-line targeted fix in `LocalEmbeddingProvider.java` (`.version(HttpClient.Version.HTTP_1_1)`), cleanly rebuilt, re-ran focused unit tests (`17/17 PASS`), and re-ran the live container integration test (`6/6 PASS`, **`NEW_LOG_LINES=0`**).

- **Final Verdict:** **`PHASE 3.9.7 COMPLETE — REAL JAVA-TO-PYTHON INTEGRATION VERIFIED`**

---

## B. Preflight

| Dimension | Value |
|---|---|
| Git Branch / HEAD | `main` @ `ba6269e2383611fb0948eede8a607c1babc265f3` (clean; already includes Phase 3.9.6 commit `ba6269e` over `67cbe5d`) |
| Working Tree (Initial) | Clean (no modified or untracked files) |
| Host Free / Total RAM | `3.22 GB` free / `13.86 GB` total (pre-start check: `2.80 GB` free — **PASS ≥ 2 GB gate**) |
| Disk Free | `C:` `31.93 GB`, `D:` `57.06 GB`, `E:` `200.46 GB` |
| Docker Engine | `29.8.1` (`0` running containers; `orynx-local-embedding-service:latest` `520 MB`, `orynx-memory-service:latest` `469 MB`) |
| Networks | `orynx_orynx-backend`, `orynx_orynx-edge`, `orynx_orynx-monitoring` |
| Semantic Memory Flags | `ORYNX_MEMORY_SEMANTIC_ENABLED=false` (default), `ORYNX_EMBED_PROVIDER=none` (default) |

---

## C. Integration Topology

```
[orynx-java-embed-it (--rm, orynx-memory-service:latest, eclipse-temurin:21-jre-alpine, 384 MiB / 1.0 CPU)]
    └─ LocalEmbeddingProvider (JDK HttpClient, HTTP/1.1, redirect NEVER, X-Service-Auth)
    └─ DNS: http://local-embedding-service:8087/v1/embeddings
        └─ Docker internal bridge network: orynx_orynx-backend (no host ports published)
            └─ [orynx-local-embedding-service-1 (non-root orynx, ro rootfs, 640 MiB / 1.0 CPU)]
                └─ FastAPI + Uvicorn (0.0.0.0:8087 internal only)
                    └─ ONNX Runtime CPU (intra=2, inter=1, concurrency semaphore=2)
                        └─ /models/multilingual-e5-small (bind-mounted :ro)
```

Note: `docker compose --profile semantic-memory up -d --no-deps local-embedding-service` used `ORYNX_LOCAL_EMBED_MODEL_DIR=C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` (matching the existing Phase 3.9.6 model cache). Container reached `running|healthy` in ~6 seconds (`POLL_4`).

---

## D. API Contract

| Item | Contract |
|---|---|
| Endpoint | `POST http://local-embedding-service:8087/v1/embeddings` |
| Auth Header | `X-Service-Auth: <ORYNX_INTERNAL_SERVICE_AUTH_TOKEN>` (constant-time `hmac.compare_digest` in Python) |
| Request JSON | `{"model":"intfloat/multilingual-e5-small","input":["..."],"input_type":"passage"\|"query","encoding_format":"float","truncate":"NONE"}` |
| Response JSON | `{"object":"list","model":"intfloat/multilingual-e5-small","data":[{"object":"embedding","index":0,"embedding":[...384 floats...]}],"usage":{"prompt_tokens":N,"total_tokens":N},"truncated_count":0}` |
| Vector Spec | `384` dimensions, finite IEEE-754 floats, L2-normalized (`norm ≈ 1.0`) |
| Protocol | **HTTP/1.1** (enforced in `LocalEmbeddingProvider` after Phase 3.9.7 `h2c` upgrade fix) |
| Redirects | `HttpClient.Redirect.NEVER` |
| Timeouts | `connectTimeout = clamp(embeddingTimeoutMs, 1000, 15000)`, `requestTimeout = max(1000, embeddingTimeoutMs)` (default `10,000 ms`) |
| Retries | None in `LocalEmbeddingProvider` (bounded non-retrying client) |
| Error Mapping | `401/403` → `INVALID_RESPONSE` (non-retryable); `413` → `INPUT_TOO_LARGE` (non-retryable); `429` → `RATE_LIMITED` (retryable); `5xx` → `UNAVAILABLE` (retryable); `HttpTimeoutException` → `TIMEOUT` (retryable); `IOException` → `UNAVAILABLE` (retryable); other `4xx` → `INVALID_RESPONSE` (non-retryable) |

---

## E. Positive Tests (Real Service, Zero Mocks)

| Test | Result | Evidence |
|---|---|---|
| `testA_realPassageEmbedding` | `PASS` | `provider=local`, `model=intfloat/multilingual-e5-small`, `dim=384`, `finite=true`, `norm=1.000000`, `passage_latency_ms=382.28` (cold JVM HTTP + first call) |
| `testB_realQueryEmbeddingAndPrefixDistinction` | `PASS` | `query_latency_ms=19.99`, `dim=384`, `norm=1.000000`, `passage_vs_query_cos=0.942749` (< `0.999`, proves query ≠ passage), `query_prefix_idempotent_cos=1.000000`, `passage_prefix_idempotent_cos=1.000000` |
| `testC_realSemanticConsistency` | `PASS` | `semantic_related_cos=0.912542`, `semantic_unrelated_cos=0.764465`, `delta=+0.148076` (all 3 vectors valid 384-d unit-norm) |
| `testD_realRepeatedCalls` | `PASS` | 8 sequential calls (4 passage, 4 query): `min=9.76 ms`, `avg=16.55 ms`, `max=37.77 ms`, `max_abs_diff=0.00000000` (deterministic, zero corruption) |

---

## F. Negative Tests

### Real Python Service Tests (Zero Mocks)

| Test | Result | Evidence |
|---|---|---|
| Missing token in `LocalEmbeddingProvider` | `PASS` | `isAvailable() == false`, throws `EmbeddingException(UNAVAILABLE, retryable=false)` before HTTP |
| Missing `X-Service-Auth` header (direct HTTP) | `PASS` | Real Python container returned `HTTP 401` |
| Wrong `X-Service-Auth` token | `PASS` | Real Python container returned `HTTP 401`; Java threw `EmbeddingException(INVALID_RESPONSE, retryable=false)` |
| Wrong model ID (`wrong/model-id`) | `PASS` | Real Python container returned `HTTP 400`; Java threw `EmbeddingException(INVALID_RESPONSE, retryable=false)` |
| Over 512 tokens (`truncate=NONE`) | `PASS` | Real Python container returned `HTTP 413`; Java threw `EmbeddingException(INPUT_TOO_LARGE, retryable=false)` |
| Connection refused (`local-embedding-service:18087`) | `PASS` | Java threw `EmbeddingException(UNAVAILABLE, retryable=true)` |
| Unreachable hostname (`nonexistent-embed-host.invalid:8087`) | `PASS` | Java threw `EmbeddingException(UNAVAILABLE, retryable=true)` |

### Controlled-Stub Tests (`LocalEmbeddingProviderTest`, in-process `HttpServer`)

| Scenario | Result | Evidence |
|---|---|---|
| Model mismatch, dimension mismatch, zero norm | `PASS` | Throws `EmbeddingException` (existing test) |
| Malformed JSON (`{not-json`), missing `embedding`, empty vector `[]` | `PASS` | Throws `EmbeddingException(INVALID_RESPONSE, retryable=false)` |
| Non-finite values (`NaN`, `"Infinity"`, `1e308` float32 overflow) | `PASS` | Throws `EmbeddingException(INVALID_RESPONSE, retryable=false)` |
| HTTP `401`, `403`, `413`, `429`, `500`, `502`, `503` & timeout | `PASS` | Exact category & retryability mapping verified |
| Missing auth token, connection refused | `PASS` | `UNAVAILABLE` (non-retryable for missing token, retryable for refused) |
| Zero NVIDIA fallback (`RoutingEmbeddingProvider`) | `PASS` | When `local` fails (`503`, `401`), spy NVIDIA server receives **0** requests |

---

## G. Performance and Resources

| Metric | First Run (pre-fix) | Second Run (HTTP/1.1 fix) |
|---|---|---|
| Cold passage HTTP latency (Java end-to-end) | `321.11 ms` | `382.28 ms` |
| Query HTTP latency (Java end-to-end) | `26.58 ms` | `19.99 ms` |
| Repeated 8-call latency (min / avg / max) | `10.46 / 24.67 / 61.88 ms` | `9.76 / 16.55 / 37.77 ms` |
| Container memory pre-test / limit | `431.1 MiB / 640 MiB (67.35%)` | — |
| Container memory post-test / limit | `430.8 MiB / 640 MiB (67.31%)` | `430.8 MiB / 640 MiB (67.31%)` |
| Container CPU (post-test) | `0.22%` | `0.19%` |
| Cumulative Python `/metrics` (both runs) | `requests=16, failures=2, auth_fail=2, queue_rej=0` | `requests=32, failures=4, auth_fail=4, queue_rej=0, tokens=498, model_ready=1` |

Timeout & safety review:
- Connect timeout bounded (`1,000–15,000 ms`), request timeout bounded (`max(1,000 ms, embeddingTimeoutMs)`), no retry loop in `LocalEmbeddingProvider`, concurrency bounded in Python by `BoundedSemaphore(2)`.
- Note: `HttpResponse.BodyHandlers.ofString()` does not enforce an explicit client-side max response byte cap; deferred (Python returns fixed 384-d float JSON bounded by `max_batch_size=8`).

---

## H. Security

| Control | Observed Value | Status |
|---|---|---|
| Authentication required | Missing/wrong token → `HTTP 401` | `PASS` |
| Secret logging | `LOG_CONTAINS_TOKEN=False` (programmatic check) | `PASS` |
| Raw input text logging | `LOG_CONTAINS_CANARY=False` (`CANARY_397_DO_NOT_LOG_PASSAGE`) | `PASS` |
| Host port mappings | `Ports={"8087/tcp":null}` (internal `expose` only) | `PASS` |
| Non-root user | `User=orynx` | `PASS` |
| Read-only root FS | `ReadonlyRootfs=true` | `PASS` |
| Capabilities dropped | `CapDrop=["ALL"]` | `PASS` |
| No-new-privileges | `SecurityOpt=["no-new-privileges:true"]` | `PASS` |
| Privileged mode | `Privileged=false` | `PASS` |
| Model artifact protection | `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small:/models/multilingual-e5-small:ro` | `PASS` |
| External / paid API calls | `0` (local ONNX CPU only, `\$0`) | `PASS` |
| HTTP/1.1 clean logs | `NEW_LOG_LINES=0` after HTTP/1.1 fix | `PASS` |

---

## I. Java Test Results

| Test Class | Execution | Found | Passed | Skipped | Failed |
|---|---|---:|---:|---:|---:|
| `LocalEmbeddingProviderTest` | Host Maven (`clean test`) | 6 | 6 | 0 | 0 |
| `QdrantVectorStoreHttpTest` | Host Maven (`clean test`) | 7 | 7 | 0 | 0 |
| `SemanticMemoryPhase34SecurityTest` | Host Maven (`clean test`) | 4 | 4 | 0 | 0 |
| `LocalEmbeddingProviderRealHttpIntegrationTest` | Host Maven (gated) | 6 | 0 | 6 | 0 |
| `LocalEmbeddingProviderRealHttpIntegrationTest` | Live Docker IT (`orynx_orynx-backend`) | 6 | 6 | 0 | 0 |

(`RoutingEmbeddingProviderTest` is not a separate file; routing isolation is tested in `LocalEmbeddingProviderTest`.)

---

## J. Changes

| File | Change | Reason |
|---|---|---|
| `services/memory-service/src/main/java/com/orynx/memory/semantic/LocalEmbeddingProvider.java` | Added `.version(HttpClient.Version.HTTP_1_1)` (+1 line) | Eliminates spurious HTTP/2 `h2c` upgrade requests against Uvicorn (removed 38 warning lines per run) |
| `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderTest.java` | Added 2 controlled-stub test methods (+106 lines) | Covers malformed JSON, missing `embedding`, empty vector, `NaN`/`Infinity`/overflow, `500`/`502`, missing auth, connection refused, and zero NVIDIA fallback |
| `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderRealHttpIntegrationTest.java` | Created (new file) | Reproducible env-gated real Java-to-Python HTTP integration test suite (`testA`–`testF`) runnable in Docker without modifying `pom.xml` |
| `PHASE_3_9_7_JAVA_PYTHON_INTEGRATION_VERIFICATION.md` | Created (this report) | Verification record |

No `pom.xml`, `docker-compose.yml`, `.env`, Qdrant, migration, or Python service files were modified.

---

## K. Cleanup

- Executed `docker compose --profile semantic-memory stop local-embedding-service` (NO `docker compose down`, NO volume removal, NO image prune).
- `orynx-java-embed-it` ran with `--rm` and is confirmed absent (`docker ps -a --filter name=orynx-java-embed-it` empty).
- `docker ps` confirms **`0` running containers**.
- Built image `orynx-local-embedding-service:latest` (`520 MB`, `208385aafc54`) and model cache preserved.
- Zero other ORYNX services were started.

---

## L. Git Integrity

- **Branch / HEAD:** `main` @ `ba6269e2383611fb0948eede8a607c1babc265f3` (unchanged)
- **Modified:**
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/LocalEmbeddingProvider.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderTest.java`
- **Untracked:**
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderRealHttpIntegrationTest.java`
  - `PHASE_3_9_7_JAVA_PYTHON_INTEGRATION_VERIFICATION.md`
- **Existing Phase 3.9.5 / 3.9.6 work:** Preserved intact.
- **Commits / pushes:** `NONE`

---

## M. Final Verdict

**`PHASE 3.9.7 COMPLETE — REAL JAVA-TO-PYTHON INTEGRATION VERIFIED`**
