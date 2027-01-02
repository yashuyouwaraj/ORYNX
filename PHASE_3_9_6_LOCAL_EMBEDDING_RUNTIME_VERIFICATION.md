# ORYNX Phase 3.9.6 — Local Embedding Container Runtime & Integration Verification

> **Status:** Isolated container runtime verification completed. Zero other ORYNX services started, zero host ports published, zero paid APIs used, semantic memory remains disabled.

---

## A. Executive Summary

The hardened `orynx-local-embedding-service` Docker container (`intfloat/multilingual-e5-small` INT8 ONNX CPU) built cleanly (`520 MB`, zero PyTorch/CUDA), reached `healthy` in ~6 seconds, passed all hardening/auth/validation/inference/concurrency checks, and used **`436.0 MiB / 640 MiB` (`68.12%`)** RAM with **`0.16%`** idle CPU.

During real container concurrency testing, a thread-safety bug was caught in `app/embedder.py` (calling `self._tokenizer.no_truncation()` inside `embed()` mutated the shared Rust `Tokenizer` under concurrent threads, causing `[200, 500]`). Fixed by removing the redundant call (truncation is already disabled once in `load()`), rebuilt, and re-verified: **`CONCURRENT_2 = [200, 200]`** and **`CONCURRENT_4_BOUNDED = [200, 200, 429, 429]`**.

- **Final Verdict:** **`PHASE 3.9.6 PARTIAL — RUNTIME VERIFIED WITH INTEGRATION GAPS`** *(container runtime fully verified; live Java-to-Python HTTP over internal network deferred because `memory-service` was intentionally not started).*

---

## B. Preflight

| Dimension | Value |
|---|---|
| Git Branch / HEAD | `main` @ `67cbe5df424c4fa9f8ece6e9ce1e6f310f2cbc64` (clean) |
| Host Free / Total RAM | `2893.1 MB` / `14188.1 MB` |
| Disk `D:` Free | `57.06 GB` |
| Docker Engine | `29.8.1` (`0` running containers) |
| Existing Networks | `orynx_orynx-backend`, `orynx_orynx-edge`, `orynx_orynx-monitoring` |
| Model Artifact Checksum | `dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88` (verified) |

---

## C. Docker Image & Container Configuration

- **Image:** `orynx-local-embedding-service:latest` (digest `sha256:208385aafc546bf9d408c15349fe972618217a112ce919bc99b8037c5b7542e8`)
- **Build Result:** `PASS` (CPU-only `python:3.12-slim`, zero PyTorch/CUDA)
- **Image Size:** `520 MB`
- **Model Mount:** `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` → `/models/multilingual-e5-small` (`rw=false`)

---

## D. Security & Hardening Verification (`docker inspect`)

| Control | Observed Value | Status |
|---|---|---|
| Non-root user | `User=orynx` | `PASS` |
| Read-only root FS | `ReadonlyRootfs=true` | `PASS` |
| Dropped capabilities | `CapDrop=[ALL]` | `PASS` |
| No-new-privileges | `SecurityOpt=[no-new-privileges:true]` | `PASS` |
| Privileged mode | `Privileged=false` | `PASS` |
| Host port mappings | `Ports={}` (internal `expose: ["8087"]` only) | `PASS` |
| Network isolation | `Networks=orynx_orynx-backend` only | `PASS` |
| Read-only model mount | `/models/multilingual-e5-small:rw=false` (write probe failed `Errno 30`) | `PASS` |
| Secret redaction / logs | Zero raw probe text, zero tokens in `docker logs`; access logs disabled | `PASS` |

---

## E. Healthcheck Verification

- Initial startup: `starting` → `healthy` in ~6 s (`POLL_3=running|healthy`).
- `GET /health/live`: `HTTP 200`
- `GET /health/ready`: `HTTP 200` (after model loaded).
- Model readiness gauge: `orynx_local_embed_model_ready 1`.

---

## F. Real Authenticated HTTP Inference (In-Container Probe)

| Check | Result |
|---|---|
| `AUTH_MISSING` (`X-Service-Auth` omitted) | `HTTP 401` (`PASS`) |
| `AUTH_WRONG` (`wrong-tok`) | `HTTP 401` (`PASS`) |
| Passage (`truncate=NONE`) | `HTTP 200`, `model=intfloat/multilingual-e5-small`, `dim=384`, `finite=True`, `norm=1.000000`, `29.0 ms` |
| Query (`truncate=NONE`) | `HTTP 200`, `model=intfloat/multilingual-e5-small`, `dim=384`, `finite=True`, `norm=1.000000`, `8.7 ms` |
| Cosine similarity (related vs unrelated) | `0.8272` vs `0.7153` (`PASS`) |
| Empty input | `HTTP 400` (`PASS`) |
| Wrong model ID | `HTTP 400` (`PASS`) |
| Batch size `2` | `HTTP 200` (`PASS`) |
| Over `512` tokens (`truncate=NONE`) | `HTTP 413` (`PASS`) |
| Concurrency `2` (after thread-safety fix) | `[200, 200]` (`PASS`) |
| Concurrency `4` (bounded semaphore `2`) | `[200, 200, 429, 429]` (`PASS`) |

---

## G. Resource Measurements (`docker stats --no-stream`)

| Metric | Value |
|---|---|
| Memory Usage / Limit | **`435.2–436.9 MiB` / `640 MiB` (`68.01%–68.27%`)** |
| CPU (idle) | `0.16%–0.21%` |
| Passage HTTP latency (incl. HTTP) | `29.0 ms` |
| Query HTTP latency (incl. HTTP) | `8.7 ms` |
| Paid API calls / external calls | **`0` / `0`** (`$0`) |

---

## H. Java Integration

- **Unit-test verified (`15/15 PASS`, `BUILD SUCCESS`):** `LocalEmbeddingProviderTest` (`4/4`), `QdrantVectorStoreHttpTest` (`7/7`), `SemanticMemoryPhase34SecurityTest` (`4/4`).
- **Real Java-to-Python HTTP integration:** **`REAL JAVA-TO-PYTHON HTTP INTEGRATION DEFERRED`** (no host port published; `memory-service` intentionally not started).

---

## I. Defect Caught & Fixed

- **File:** `services/local-embedding-service/app/embedder.py`
- **Issue:** `self._tokenizer.no_truncation()` inside `embed()` mutated the shared Rust `Tokenizer` under concurrent threads (`CONCURRENT_2 = [200, 500]`).
- **Fix:** Removed the redundant call inside `embed()` (truncation is already disabled once during `load()`). Rebuilt and verified `CONCURRENT_2 = [200, 200]` and `CONCURRENT_4_BOUNDED = [200, 200, 429, 429]`.

---

## J. Runtime Cleanup

- Executed `docker compose --profile semantic-memory stop local-embedding-service` (NO `docker compose down`, NO volume removal, NO image prune).
- `docker ps` confirms **`0` running containers**. Built image `orynx-local-embedding-service:latest` preserved.
- Zero other ORYNX services started or modified.

---

## K. Git Integrity

- **Final HEAD:** `67cbe5df424c4fa9f8ece6e9ce1e6f310f2cbc64`
- **Modified:** `services/local-embedding-service/app/embedder.py` (2-line concurrency fix)
- **Untracked:** `PHASE_3_9_6_LOCAL_EMBEDDING_RUNTIME_VERIFICATION.md`
- **Commits/pushes:** `NONE`

---

## L. Final Verdict

**`PHASE 3.9.6 PARTIAL — RUNTIME VERIFIED WITH INTEGRATION GAPS`**
