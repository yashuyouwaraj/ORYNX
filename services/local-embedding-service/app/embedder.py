from __future__ import annotations

import json
import os
from dataclasses import dataclass
from typing import Any

import numpy as np

PASSAGE_PREFIX = "passage: "
QUERY_PREFIX = "query: "


class EmbeddingValidationError(ValueError):
    """Raised on invalid input text or malformed request parameters (HTTP 400)."""


class InputTooLargeError(ValueError):
    """Raised when input exceeds max token budget with truncate=NONE (HTTP 413)."""


class ModelUnavailableError(RuntimeError):
    """Raised when the local ONNX model is not loaded or fails inference (HTTP 503)."""


class InvalidVectorError(RuntimeError):
    """Raised when produced embeddings fail dimension, finiteness, or norm checks."""


@dataclass(frozen=True)
class EmbedResult:
    vectors: list[list[float]]
    total_tokens: int
    truncated_count: int


def apply_e5_prefix(text: str, input_type: str) -> str:
    """Applies E5 passage/query prefix exactly once without double-prefixing."""
    if not isinstance(text, str):
        raise EmbeddingValidationError("Input item must be a string")
    stripped = text.strip()
    if not stripped:
        raise EmbeddingValidationError("Input text must not be empty")
    if input_type not in ("passage", "query"):
        raise EmbeddingValidationError("input_type must be 'passage' or 'query'")

    lower = stripped.lower()
    if lower.startswith(PASSAGE_PREFIX):
        return f"{PASSAGE_PREFIX}{stripped[len(PASSAGE_PREFIX):].strip()}" if input_type == "passage" else f"{QUERY_PREFIX}{stripped[len(PASSAGE_PREFIX):].strip()}"
    if lower.startswith(QUERY_PREFIX):
        return f"{QUERY_PREFIX}{stripped[len(QUERY_PREFIX):].strip()}" if input_type == "query" else f"{PASSAGE_PREFIX}{stripped[len(QUERY_PREFIX):].strip()}"
    prefix = PASSAGE_PREFIX if input_type == "passage" else QUERY_PREFIX
    return f"{prefix}{stripped}"


def mean_pool(hidden_states: np.ndarray, attention_mask: np.ndarray) -> np.ndarray:
    """Attention-mask-aware mean pooling over token dimension (axis=1)."""
    if hidden_states.ndim != 3:
        raise InvalidVectorError("Expected 3D hidden states [batch, seq, dim]")
    if attention_mask.ndim != 2 or attention_mask.shape[:2] != hidden_states.shape[:2]:
        raise InvalidVectorError("attention_mask shape must match [batch, seq]")
    mask = attention_mask.astype(np.float32)[..., None]
    summed = np.sum(hidden_states.astype(np.float32) * mask, axis=1)
    counts = np.clip(np.sum(mask, axis=1), a_min=1e-9, a_max=None)
    return summed / counts


def normalize_and_validate(vectors: np.ndarray, expected_dim: int) -> list[list[float]]:
    """L2-normalizes vectors and validates finite float32 output, dim, and unit norm."""
    if vectors.ndim != 2 or vectors.shape[1] != expected_dim:
        raise InvalidVectorError(
            f"Unexpected embedding dimension: expected {expected_dim}, got {vectors.shape[-1] if vectors.ndim >= 1 else 0}"
        )
    if not np.all(np.isfinite(vectors)):
        raise InvalidVectorError("Embedding vector contains NaN or infinite values")

    arr = vectors.astype(np.float32, copy=False)
    norms = np.linalg.norm(arr, axis=1, keepdims=True)
    if np.any(norms <= 1e-12) or not np.all(np.isfinite(norms)):
        raise InvalidVectorError("Embedding vector has zero or non-finite norm")

    normalized = (arr / norms).astype(np.float32)
    if not np.all(np.isfinite(normalized)):
        raise InvalidVectorError("Normalized embedding vector contains non-finite values")
    check_norms = np.linalg.norm(normalized, axis=1)
    if not np.all(np.abs(check_norms - 1.0) < 1e-3):
        raise InvalidVectorError("Normalized embedding vector failed unit-norm tolerance check")
    return normalized.tolist()


def validate_metadata(metadata: dict[str, Any], expected_model_id: str, expected_dim: int) -> None:
    if metadata.get("model_id") != expected_model_id:
        raise ModelUnavailableError("Model metadata model_id mismatch")
    if int(metadata.get("dimensions", -1)) != expected_dim:
        raise ModelUnavailableError("Model metadata dimensions mismatch")
    if not metadata.get("revision"):
        raise ModelUnavailableError("Model metadata missing pinned revision")
    if not metadata.get("onnx_sha256"):
        raise ModelUnavailableError("Model metadata missing onnx_sha256 checksum")


class OnnxLocalEmbedder:
    """CPU-only ONNX Runtime embedder for intfloat/multilingual-e5-small."""

    def __init__(
        self,
        model_id: str,
        model_dir: str,
        onnx_filename: str = "model_qint8_avx512_vnni.onnx",
        tokenizer_filename: str = "tokenizer.json",
        metadata_filename: str = "metadata.json",
        dimensions: int = 384,
        max_tokens: int = 512,
        intra_op_threads: int = 2,
        inter_op_threads: int = 1,
    ) -> None:
        self.model_id = model_id
        self.model_dir = model_dir
        self.onnx_filename = onnx_filename
        self.tokenizer_filename = tokenizer_filename
        self.metadata_filename = metadata_filename
        self.dimensions = dimensions
        self.max_tokens = max_tokens
        self.intra_op_threads = intra_op_threads
        self.inter_op_threads = inter_op_threads
        self._session: Any = None
        self._tokenizer: Any = None
        self._input_names: set[str] = set()
        self.metadata: dict[str, Any] = {}

    @property
    def is_ready(self) -> bool:
        return self._session is not None and self._tokenizer is not None

    def load(self) -> None:
        import hashlib

        if not os.path.isdir(self.model_dir):
            raise ModelUnavailableError(f"Model directory missing: {self.model_dir}")

        meta_path = os.path.join(self.model_dir, self.metadata_filename)
        onnx_path = os.path.join(self.model_dir, self.onnx_filename)
        tok_path = os.path.join(self.model_dir, self.tokenizer_filename)

        if not os.path.isfile(onnx_path) or os.path.getsize(onnx_path) == 0:
            raise ModelUnavailableError("Required ONNX model file missing or empty")
        if not os.path.isfile(tok_path) or os.path.getsize(tok_path) == 0:
            raise ModelUnavailableError("Required tokenizer file missing or empty")

        if os.path.isfile(meta_path):
            with open(meta_path, "r", encoding="utf-8") as fh:
                self.metadata = json.load(fh)
            validate_metadata(self.metadata, self.model_id, self.dimensions)
            expected_sha = str(self.metadata.get("onnx_sha256", "")).strip().lower()
            h = hashlib.sha256()
            with open(onnx_path, "rb") as fh:
                for chunk in iter(lambda: fh.read(1024 * 1024), b""):
                    h.update(chunk)
            if h.hexdigest().lower() != expected_sha:
                raise ModelUnavailableError("ONNX model checksum mismatch")

        import onnxruntime as ort
        from tokenizers import Tokenizer

        opts = ort.SessionOptions()
        opts.intra_op_num_threads = self.intra_op_threads
        opts.inter_op_num_threads = self.inter_op_threads
        opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL

        tok = Tokenizer.from_file(tok_path)
        if hasattr(tok, "no_truncation"):
            tok.no_truncation()
        else:
            tok.truncation = None
        if hasattr(tok, "compile"):
            tok = tok.compile()
        self._tokenizer = tok
        self._session = ort.InferenceSession(onnx_path, sess_options=opts, providers=["CPUExecutionProvider"])
        self._input_names = {i.name for i in self._session.get_inputs()}

    def embed(self, texts: list[str], input_type: str, truncate: str = "NONE") -> EmbedResult:
        if not self.is_ready:
            raise ModelUnavailableError("Embedding model is not loaded")
        if not texts:
            raise EmbeddingValidationError("input must not be empty")
        if truncate not in ("NONE", "END"):
            raise EmbeddingValidationError("truncate must be 'NONE' or 'END'")

        prefixed = [apply_e5_prefix(t, input_type) for t in texts]
        raw_encodings = self._tokenizer.encode_batch(prefixed)

        truncated_count = 0
        encoded_ids: list[list[int]] = []
        encoded_masks: list[list[int]] = []
        total_tokens = 0

        for enc in raw_encodings:
            ids = list(enc.ids)
            if len(ids) > self.max_tokens:
                if truncate == "NONE":
                    raise InputTooLargeError(f"Input exceeds maximum token length ({self.max_tokens})")
                truncated_count += 1
                ids = ids[: self.max_tokens - 1] + [ids[-1]]
            total_tokens += len(ids)
            encoded_ids.append(ids)
            encoded_masks.append([1] * len(ids))

        max_len = max(len(x) for x in encoded_ids)
        pad_id = self._tokenizer.token_to_id("<pad>")
        if pad_id is None:
            pad_id = 0

        input_ids = np.full((len(encoded_ids), max_len), pad_id, dtype=np.int64)
        attention_mask = np.zeros((len(encoded_ids), max_len), dtype=np.int64)
        for i, (ids, mask) in enumerate(zip(encoded_ids, encoded_masks)):
            input_ids[i, : len(ids)] = ids
            attention_mask[i, : len(mask)] = mask

        feeds: dict[str, np.ndarray] = {
            "input_ids": input_ids,
            "attention_mask": attention_mask,
        }
        if "token_type_ids" in self._input_names:
            feeds["token_type_ids"] = np.zeros_like(input_ids, dtype=np.int64)

        outputs = self._session.run(None, feeds)
        if not outputs:
            raise InvalidVectorError("ONNX session returned no outputs")

        pooled = mean_pool(np.asarray(outputs[0]), attention_mask)
        normalized = normalize_and_validate(pooled, self.dimensions)
        return EmbedResult(vectors=normalized, total_tokens=total_tokens, truncated_count=truncated_count)
