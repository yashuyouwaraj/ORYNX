from __future__ import annotations

import logging
import threading
import time

import numpy as np
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.embedder import (
    EmbedResult,
    EmbeddingValidationError,
    InputTooLargeError,
    InvalidVectorError,
    ModelUnavailableError,
    apply_e5_prefix,
    mean_pool,
    normalize_and_validate,
    validate_metadata,
)
from app.main import create_app

AUTH = {"X-Service-Auth": "test-internal-secret-token"}


class FakeEmbedder:
    def __init__(self, ready: bool = True, delay: float = 0.0, error: Exception | None = None) -> None:
        self.is_ready = ready
        self.delay = delay
        self.error = error
        self.seen_calls: list[tuple[list[str], str, str]] = []

    def embed(self, texts: list[str], input_type: str, truncate: str = "NONE") -> EmbedResult:
        if self.delay:
            time.sleep(self.delay)
        if self.error:
            raise self.error
        self.seen_calls.append((list(texts), input_type, truncate))
        vecs = []
        for i, t in enumerate(texts):
            _ = apply_e5_prefix(t, input_type)
            v = np.zeros(384, dtype=np.float32)
            v[i % 384] = 1.0
            vecs.append(v.tolist())
        return EmbedResult(vectors=vecs, total_tokens=len(texts) * 5, truncated_count=0)


def _settings(max_concurrency: int = 2) -> Settings:
    return Settings(
        model_id="intfloat/multilingual-e5-small",
        dimensions=384,
        max_tokens=512,
        max_batch_size=8,
        max_concurrency=max_concurrency,
        service_auth_token="test-internal-secret-token",
    )


def test_metadata_validation_accepts_pinned_and_rejects_mismatches() -> None:
    good = {
        "model_id": "intfloat/multilingual-e5-small",
        "dimensions": 384,
        "revision": "614241f622f53c4eeff9890bdc4f31cfecc418b3",
        "onnx_sha256": "abc123",
    }
    validate_metadata(good, "intfloat/multilingual-e5-small", 384)
    with pytest.raises(ModelUnavailableError):
        validate_metadata({**good, "model_id": "other"}, "intfloat/multilingual-e5-small", 384)
    with pytest.raises(ModelUnavailableError):
        validate_metadata({**good, "dimensions": 1024}, "intfloat/multilingual-e5-small", 384)
    with pytest.raises(ModelUnavailableError):
        validate_metadata({**good, "revision": ""}, "intfloat/multilingual-e5-small", 384)
    with pytest.raises(ModelUnavailableError):
        validate_metadata({**good, "onnx_sha256": ""}, "intfloat/multilingual-e5-small", 384)


def test_e5_prefix_applies_once_and_rejects_empty() -> None:
    assert apply_e5_prefix("hello world", "passage") == "passage: hello world"
    assert apply_e5_prefix("hello world", "query") == "query: hello world"
    assert apply_e5_prefix("passage: hello", "passage") == "passage: hello"
    assert apply_e5_prefix("query: hello", "query") == "query: hello"
    assert apply_e5_prefix("passage: hello", "query") == "query: hello"
    with pytest.raises(EmbeddingValidationError):
        apply_e5_prefix("   ", "passage")


def test_attention_mask_mean_pooling_ignores_padding() -> None:
    hidden = np.array([[[2.0, 4.0], [6.0, 8.0], [100.0, 200.0]]], dtype=np.float32)
    mask = np.array([[1, 1, 0]], dtype=np.int64)
    pooled = mean_pool(hidden, mask)
    assert np.allclose(pooled, [[4.0, 6.0]])


def test_normalize_and_validate_checks_dim_finiteness_and_zero_norm() -> None:
    v = np.zeros((1, 384), dtype=np.float32)
    v[0, 0] = 3.0
    v[0, 1] = 4.0
    out = normalize_and_validate(v, 384)
    assert len(out[0]) == 384
    assert abs(np.linalg.norm(out[0]) - 1.0) < 1e-3

    with pytest.raises(InvalidVectorError):
        normalize_and_validate(np.ones((1, 128), dtype=np.float32), 384)
    bad_nan = v.copy()
    bad_nan[0, 0] = np.nan
    with pytest.raises(InvalidVectorError):
        normalize_and_validate(bad_nan, 384)
    bad_inf = v.copy()
    bad_inf[0, 0] = np.inf
    with pytest.raises(InvalidVectorError):
        normalize_and_validate(bad_inf, 384)
    with pytest.raises(InvalidVectorError):
        normalize_and_validate(np.zeros((1, 384), dtype=np.float32), 384)


def test_health_readiness_and_auth_fail_closed() -> None:
    client_down = TestClient(create_app(_settings(), FakeEmbedder(ready=False)))
    assert client_down.get("/health/live").status_code == 200
    assert client_down.get("/health/ready").status_code == 503

    client_up = TestClient(create_app(_settings(), FakeEmbedder(ready=True)))
    assert client_up.get("/health/ready").status_code == 200

    body = {"model": "intfloat/multilingual-e5-small", "input": ["hello"], "input_type": "passage"}
    assert client_up.post("/v1/embeddings", json=body).status_code == 401
    assert client_up.post("/v1/embeddings", json=body, headers={"X-Service-Auth": "wrong"}).status_code == 401


def test_batch_passage_and_query_embeddings_and_no_secret_logging(caplog) -> None:
    caplog.set_level(logging.INFO)
    fake = FakeEmbedder(ready=True)
    client = TestClient(create_app(_settings(), fake))

    resp = client.post(
        "/v1/embeddings",
        json={
            "model": "intfloat/multilingual-e5-small",
            "input": ["sensitive memory alpha", "sensitive memory beta"],
            "input_type": "passage",
            "truncate": "NONE",
        },
        headers=AUTH,
    )
    assert resp.status_code == 200
    data = resp.json()
    assert data["model"] == "intfloat/multilingual-e5-small"
    assert len(data["data"]) == 2
    assert len(data["data"][0]["embedding"]) == 384
    assert data["usage"]["total_tokens"] == 10
    assert "sensitive memory alpha" not in caplog.text
    assert "test-internal-secret-token" not in caplog.text

    q_resp = client.post(
        "/v1/embeddings",
        json={"model": "intfloat/multilingual-e5-small", "input": "search query", "input_type": "query"},
        headers=AUTH,
    )
    assert q_resp.status_code == 200
    assert fake.seen_calls[-1][1] == "query"


def test_error_status_mapping_and_bounded_concurrency() -> None:
    body = {"model": "intfloat/multilingual-e5-small", "input": ["x"], "input_type": "passage"}

    c413 = TestClient(create_app(_settings(), FakeEmbedder(error=InputTooLargeError("too long"))))
    assert c413.post("/v1/embeddings", json=body, headers=AUTH).status_code == 413

    c503 = TestClient(create_app(_settings(), FakeEmbedder(ready=False)))
    assert c503.post("/v1/embeddings", json=body, headers=AUTH).status_code == 503

    c400_model = TestClient(create_app(_settings(), FakeEmbedder(ready=True)))
    assert c400_model.post("/v1/embeddings", json={**body, "model": "wrong"}, headers=AUTH).status_code == 400
    assert c400_model.post("/v1/embeddings", json={**body, "input": []}, headers=AUTH).status_code == 400
    assert c400_model.post("/v1/embeddings", json={**body, "input": ["a"] * 9}, headers=AUTH).status_code == 400

    c500 = TestClient(create_app(_settings(), FakeEmbedder(error=InvalidVectorError("nan"))))
    assert c500.post("/v1/embeddings", json=body, headers=AUTH).status_code == 500

    slow_client = TestClient(create_app(_settings(max_concurrency=1), FakeEmbedder(delay=0.25)))
    codes: list[int] = []

    def hit() -> None:
        r = slow_client.post("/v1/embeddings", json=body, headers=AUTH)
        codes.append(r.status_code)

    t1 = threading.Thread(target=hit)
    t2 = threading.Thread(target=hit)
    t1.start()
    time.sleep(0.05)
    t2.start()
    t1.join()
    t2.join()
    assert 200 in codes
    assert 429 in codes
    metrics_text = slow_client.get("/metrics").text
    assert "orynx_local_embed_queue_rejected_total 1" in metrics_text


def test_model_dir_defaults_override_missing_and_checksum_validation(monkeypatch, tmp_path) -> None:
    import json
    import urllib.request
    from app.embedder import OnnxLocalEmbedder

    # Default container model path matches Compose mount path.
    monkeypatch.delenv("ORYNX_EMBED_MODEL_DIR", raising=False)
    assert Settings.from_env().model_dir == "/models/multilingual-e5-small"

    # Explicit env override respected.
    monkeypatch.setenv("ORYNX_EMBED_MODEL_DIR", "/custom/models/e5")
    assert Settings.from_env().model_dir == "/custom/models/e5"

    # Fail if any runtime download is attempted.
    def _no_download(*args, **kwargs):
        raise AssertionError("Runtime model download is prohibited")

    monkeypatch.setattr(urllib.request, "urlopen", _no_download)
    monkeypatch.setattr(urllib.request, "urlretrieve", _no_download)

    # Missing model directory fails clearly.
    missing_dir = tmp_path / "does-not-exist"
    with pytest.raises(ModelUnavailableError, match="directory missing"):
        OnnxLocalEmbedder("intfloat/multilingual-e5-small", str(missing_dir)).load()

    # Empty model directory (missing ONNX file) fails clearly.
    empty_dir = tmp_path / "empty"
    empty_dir.mkdir()
    with pytest.raises(ModelUnavailableError, match="ONNX model file missing"):
        OnnxLocalEmbedder("intfloat/multilingual-e5-small", str(empty_dir)).load()

    # Corrupted ONNX file with mismatched checksum fails clearly before ORT load.
    bad_dir = tmp_path / "bad"
    bad_dir.mkdir()
    (bad_dir / "model_qint8_avx512_vnni.onnx").write_bytes(b"corrupted-weights")
    (bad_dir / "tokenizer.json").write_text("{}", encoding="utf-8")
    (bad_dir / "metadata.json").write_text(
        json.dumps({
            "model_id": "intfloat/multilingual-e5-small",
            "dimensions": 384,
            "revision": "614241f622f53c4eeff9890bdc4f31cfecc418b3",
            "onnx_sha256": "0" * 64,
        }),
        encoding="utf-8",
    )
    with pytest.raises(ModelUnavailableError, match="checksum mismatch"):
        OnnxLocalEmbedder("intfloat/multilingual-e5-small", str(bad_dir)).load()
