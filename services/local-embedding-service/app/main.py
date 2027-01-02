from __future__ import annotations

import hmac
import logging
import threading
import time
from contextlib import asynccontextmanager
from typing import Literal

from fastapi import FastAPI, Header, HTTPException, Response
from pydantic import BaseModel, Field

from app.config import Settings
from app.embedder import (
    EmbeddingValidationError,
    InputTooLargeError,
    InvalidVectorError,
    ModelUnavailableError,
    OnnxLocalEmbedder,
)

logger = logging.getLogger("orynx.local_embedding")
logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
logging.getLogger("uvicorn.access").disabled = True


class Metrics:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.requests_total = 0
        self.failures_total = 0
        self.auth_failures_total = 0
        self.queue_rejected_total = 0
        self.tokens_total = 0
        self.truncated_total = 0
        self.latency_ms_sum = 0.0
        self.last_batch_size = 0

    def render(self, model_ready: bool) -> str:
        with self._lock:
            lines = [
                "# TYPE orynx_local_embed_requests_total counter",
                f"orynx_local_embed_requests_total {self.requests_total}",
                "# TYPE orynx_local_embed_failures_total counter",
                f"orynx_local_embed_failures_total {self.failures_total}",
                "# TYPE orynx_local_embed_auth_failures_total counter",
                f"orynx_local_embed_auth_failures_total {self.auth_failures_total}",
                "# TYPE orynx_local_embed_queue_rejected_total counter",
                f"orynx_local_embed_queue_rejected_total {self.queue_rejected_total}",
                "# TYPE orynx_local_embed_tokens_total counter",
                f"orynx_local_embed_tokens_total {self.tokens_total}",
                "# TYPE orynx_local_embed_truncated_total counter",
                f"orynx_local_embed_truncated_total {self.truncated_total}",
                "# TYPE orynx_local_embed_latency_ms_sum counter",
                f"orynx_local_embed_latency_ms_sum {self.latency_ms_sum:.3f}",
                "# TYPE orynx_local_embed_last_batch_size gauge",
                f"orynx_local_embed_last_batch_size {self.last_batch_size}",
                "# TYPE orynx_local_embed_model_ready gauge",
                f"orynx_local_embed_model_ready {1 if model_ready else 0}",
            ]
        return "\n".join(lines) + "\n"


class EmbeddingRequest(BaseModel):
    model: str = Field(..., min_length=1)
    input: str | list[str]
    input_type: Literal["passage", "query"] = "passage"
    encoding_format: Literal["float"] = "float"
    truncate: Literal["NONE", "END"] = "NONE"


def create_app(settings: Settings | None = None, embedder: OnnxLocalEmbedder | None = None) -> FastAPI:
    cfg = settings or Settings.from_env()
    model = embedder or OnnxLocalEmbedder(
        model_id=cfg.model_id,
        model_dir=cfg.model_dir,
        onnx_filename=cfg.onnx_filename,
        tokenizer_filename=cfg.tokenizer_filename,
        metadata_filename=cfg.metadata_filename,
        dimensions=cfg.dimensions,
        max_tokens=cfg.max_tokens,
        intra_op_threads=cfg.intra_op_threads,
        inter_op_threads=cfg.inter_op_threads,
    )
    metrics = Metrics()
    semaphore = threading.BoundedSemaphore(value=cfg.max_concurrency)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if embedder is None:
            try:
                model.load()
                logger.info("Local embedding model loaded: model_id=%s dim=%d", cfg.model_id, cfg.dimensions)
            except Exception as exc:
                logger.warning("Local embedding model not ready at startup: %s", exc.__class__.__name__)
        yield

    app = FastAPI(title="ORYNX Local Embedding Service", docs_url=None, redoc_url=None, lifespan=lifespan)

    @app.get("/health/live")
    def live() -> dict[str, str]:
        return {"status": "UP"}

    @app.get("/health/ready")
    def ready() -> Response:
        if not model.is_ready:
            return Response(content='{"status":"DOWN","reason":"model_not_loaded"}', status_code=503, media_type="application/json")
        return Response(content='{"status":"UP"}', status_code=200, media_type="application/json")

    @app.get("/metrics")
    def prometheus_metrics() -> Response:
        return Response(content=metrics.render(model.is_ready), media_type="text/plain; version=0.0.4")

    @app.post("/v1/embeddings")
    def embeddings(
        payload: EmbeddingRequest,
        x_service_auth: str | None = Header(default=None, alias="X-Service-Auth"),
    ) -> dict:
        expected_token = cfg.service_auth_token
        if not expected_token or not x_service_auth or not hmac.compare_digest(
            expected_token.encode("utf-8"), x_service_auth.strip().encode("utf-8")
        ):
            with metrics._lock:
                metrics.auth_failures_total += 1
            raise HTTPException(status_code=401, detail="Unauthorized")

        if payload.model.strip() != cfg.model_id:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=400, detail="Unsupported embedding model")

        if not model.is_ready:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=503, detail="Embedding model unavailable")

        texts = [payload.input] if isinstance(payload.input, str) else list(payload.input)
        if not texts or len(texts) > cfg.max_batch_size:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=400, detail=f"Batch size must be between 1 and {cfg.max_batch_size}")

        if not semaphore.acquire(blocking=False):
            with metrics._lock:
                metrics.queue_rejected_total += 1
            raise HTTPException(status_code=429, detail="Embedding concurrency capacity exceeded")

        started = time.perf_counter()
        try:
            result = model.embed(texts, input_type=payload.input_type, truncate=payload.truncate)
            elapsed_ms = (time.perf_counter() - started) * 1000.0
            with metrics._lock:
                metrics.requests_total += 1
                metrics.tokens_total += result.total_tokens
                metrics.truncated_total += result.truncated_count
                metrics.latency_ms_sum += elapsed_ms
                metrics.last_batch_size = len(texts)
            return {
                "object": "list",
                "model": cfg.model_id,
                "data": [
                    {"object": "embedding", "index": idx, "embedding": vec}
                    for idx, vec in enumerate(result.vectors)
                ],
                "usage": {
                    "prompt_tokens": result.total_tokens,
                    "total_tokens": result.total_tokens,
                },
                "truncated_count": result.truncated_count,
            }
        except EmbeddingValidationError as exc:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=400, detail=str(exc)) from None
        except InputTooLargeError as exc:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=413, detail=str(exc)) from None
        except ModelUnavailableError:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=503, detail="Embedding model unavailable") from None
        except InvalidVectorError:
            with metrics._lock:
                metrics.failures_total += 1
            raise HTTPException(status_code=500, detail="Embedding validation failed") from None
        except Exception:
            with metrics._lock:
                metrics.failures_total += 1
            logger.error("Unexpected local embedding inference error")
            raise HTTPException(status_code=500, detail="Embedding inference failed") from None
        finally:
            semaphore.release()

    return app


app = create_app()
