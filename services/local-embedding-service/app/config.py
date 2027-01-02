from __future__ import annotations

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    model_id: str = "intfloat/multilingual-e5-small"
    model_dir: str = "/models/multilingual-e5-small"
    onnx_filename: str = "model_qint8_avx512_vnni.onnx"
    tokenizer_filename: str = "tokenizer.json"
    metadata_filename: str = "metadata.json"
    expected_revision: str = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
    dimensions: int = 384
    max_tokens: int = 512
    max_batch_size: int = 8
    max_concurrency: int = 2
    intra_op_threads: int = 2
    inter_op_threads: int = 1
    service_auth_token: str = ""
    port: int = 8087

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            model_id=os.getenv("ORYNX_EMBED_MODEL_ID", "intfloat/multilingual-e5-small").strip(),
            model_dir=os.getenv("ORYNX_EMBED_MODEL_DIR", "/models/multilingual-e5-small").strip(),
            onnx_filename=os.getenv("ORYNX_EMBED_ONNX_FILE", "model_qint8_avx512_vnni.onnx").strip(),
            tokenizer_filename=os.getenv("ORYNX_EMBED_TOKENIZER_FILE", "tokenizer.json").strip(),
            metadata_filename=os.getenv("ORYNX_EMBED_METADATA_FILE", "metadata.json").strip(),
            expected_revision=os.getenv(
                "ORYNX_EMBED_MODEL_REVISION", "614241f622f53c4eeff9890bdc4f31cfecc418b3"
            ).strip(),
            dimensions=max(1, int(os.getenv("ORYNX_EMBED_DIMENSIONS", "384"))),
            max_tokens=max(16, min(512, int(os.getenv("ORYNX_EMBED_MAX_TOKENS", "512")))),
            max_batch_size=max(1, min(32, int(os.getenv("ORYNX_EMBED_MAX_BATCH_SIZE", "8")))),
            max_concurrency=max(1, min(8, int(os.getenv("ORYNX_EMBED_MAX_CONCURRENCY", "2")))),
            intra_op_threads=max(1, min(8, int(os.getenv("ORYNX_EMBED_INTRA_THREADS", "2")))),
            inter_op_threads=max(1, min(4, int(os.getenv("ORYNX_EMBED_INTER_THREADS", "1")))),
            service_auth_token=os.getenv("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN", "").strip(),
            port=int(os.getenv("PORT", "8087")),
        )
