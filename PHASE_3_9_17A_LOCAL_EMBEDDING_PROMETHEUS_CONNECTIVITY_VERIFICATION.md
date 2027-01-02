# ORYNX Phase 3.9.17A — Local Embedding Prometheus Connectivity Verification

## 1. Git branch and HEAD

- Branch: `main`
- HEAD: `6beeb8295ec5d69c2e07693122bba44f9ac731c3`
- Commits / pushes made: **none**

## 2. Preflight resources

| Item | Observed Value |
|---|---|
| Host RAM before start | `2.37 GB / 13.86 GB` free |
| Disk free (`C:` / `D:` / `E:`) | `31.47 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` |
| Containers (running / total) | `0` / `18` |
| Volumes / network | `8` volumes / `orynx_orynx-monitoring` (`172.29.22.0/24`) |

## 3. Image digests

- `orynx-local-embedding-service`: `sha256:208385aafc546bf9d408c15349fe972618217a112ce919bc99b8037c5b7542e8` (`--pull=never`)
- `prom/prometheus`: `sha256:2659f4c2ebb718e7695cb9b25ffa7d6be64db013daba13e05c875451cf51b0d3` (`--pull=never`)

## 4. Model checksum verification

Host cache `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small`:
- `model_qint8_avx512_vnni.onnx`: `dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88` (**MATCH**)
- `tokenizer.json`: `0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39` (**MATCH**)

## 5. Container startup evidence

- `orynx-embed-3917-verify`: CID `e2753de437337ca72fe65e4617cd4343f986559f245c169d00b318370bd2edef`
  - Log: `Local embedding model loaded: model_id=intfloat/multilingual-e5-small dim=384` (zero downloads, zero credentials)
- `orynx-prom-3917-verify`: CID `346b6fb20e237f3f20e0e89dc78c7f7e716e342909e4ddbf90c615b5724c7e84`
  - Config loaded in `32.24ms`; `TMPFS_MAGIC` storage; zero errors, zero secrets

## 6. Docker DNS resolution

- Prometheus resolved `local-embedding-service:8087` on `orynx_orynx-monitoring` (`127.0.0.11:53`) and scraped it successfully across both consecutive cycles (`health=up`, `err=''`).
- *(Observation: BusyBox `nslookup` returned `No answer` due to search-domain/IPv6 query quirks; authoritative verification is Prometheus's actual Go DNS resolution + two live HTTP `200` scrapes.)*

## 7. Health endpoint results

- `/health/live`: `{"status":"UP"}`
- `/health/ready`: `{"status":"UP"}` (attempt 3)
- `/metrics`: HTTP `200`, `9` samples exposed immediately without any embedding workload

## 8. Prometheus readiness

- `/-/ready`: `Prometheus Server is Ready.` (attempt 2)
- `LocalEmbeddingModelNotReady` rule: `health=ok`, `state=inactive`, `lastEval=2027-01-02T13:38:59.12874553Z`, `err=''`

## 9. Scrape target status (`local-embedding-service:8087`)

| Cycle | Health | Last Scrape (UTC) | Duration | Error |
|---|---|---|---:|---|
| Cycle 1 | **`up`** | `2027-01-02T13:38:35.359306342Z` | `4.18 ms` | `''` |
| Cycle 2 | **`up`** | `2027-01-02T13:38:50.359306342Z` | `3.33 ms` | `''` |

(`memory-service:9100` remained `down` / `no such host` as expected because Option 2 was NOT authorized.)

## 10. Actual metric query results

| Query | Value | Labels |
|---|---:|---|
| `up{job="local-embedding-service"}` | `1` | `instance`, `job`, `service` |
| `orynx_local_embed_model_ready` | `1` | `instance`, `job`, `service` |
| `scrape_samples_scraped{job="local-embedding-service"}` | `9` | `instance`, `job`, `service` |
| `orynx_local_embed_requests_total` | `0` | bounded only |
| `orynx_local_embed_failures_total` | `0` | bounded only |
| `orynx_local_embed_auth_failures_total` | `0` | bounded only |
| `orynx_local_embed_queue_rejected_total` | `0` | bounded only |
| `orynx_local_embed_tokens_total` | `0` | bounded only |
| `orynx_local_embed_truncated_total` | `0` | bounded only |
| `orynx_local_embed_latency_ms_sum` | `0` | bounded only |
| `orynx_local_embed_last_batch_size` | `0` | bounded only |

## 11. Resource measurements

| Container / Host | Memory | CPU | PIDs |
|---|---|---:|---:|
| `orynx-embed-3917-verify` | **`452.5 MiB / 640 MiB` (`70.70%`)** | `0.17%` | `4` |
| `orynx-prom-3917-verify` | **`33.07 MiB / 256 MiB` (`12.92%`)** | `0.48%` | `21` |
| Combined containers | **`485.57 MiB / 896 MiB`** | `0.65%` | `25` |
| Host free RAM during run | **`0.97 GB / 13.86 GB`** | — | — |

## 12. Security verification

- Zero host ports: `Ports={"8087/tcp":null}` (embedder), `Ports={"9090/tcp":null}` (Prometheus).
- Hardening: `ReadonlyRootfs=true`, `CapDrop=["ALL"]`, `SecurityOpt=["no-new-privileges:true"]`.
- Model mount read-only: `/models/multilingual-e5-small:RW=false`.
- Single internal network: `orynx_orynx-monitoring`.
- Zero model downloads, zero paid inference APIs, zero credentials in logs, zero existing volumes modified.

## 13. Cleanup evidence

- Removed `orynx-prom-3917-verify` and `orynx-embed-3917-verify` (`CLEANUP_REMOVED=orynx-prom-3917-verify,orynx-embed-3917-verify`).
- Original stopped containers (`18`), volumes (`8`), images, and networks preserved untouched.

## 14. Feature flags and allowlists

- `memory-service`: `enabled=false`, `indexer-enabled=false`, `embedding-provider=none`, `allowed-org-ref-ids=` (empty).
- `orchestrator-service`: `orynx.ai.kernel.semantic-memory.enabled=false`, `allowed-org-ref-ids=` (empty).
- `SEMANTIC MEMORY ACTIVATION NOT PERFORMED` | `NO ORGANIZATION ENABLED`.

## 15. Remaining limitations

- `memory-service:9100` live scrape still requires Option 2 (rebuild stale `2026-12-08` image + disposable `postgres:17`, separate authorization).
- Host free RAM dipped to `0.97 GB / 13.86 GB` during the combined Option 1 run — avoid stacking additional containers simultaneously on this workstation.
- No canary organization identifier designated.

## Final verdict

`PHASE 3.9.17A COMPLETE — EMBEDDING METRICS LIVE SCRAPE VERIFIED`
