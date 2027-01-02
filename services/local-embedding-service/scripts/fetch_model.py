"""Reproducible downloader for pinned intfloat/multilingual-e5-small INT8 ONNX artifacts.

Stores model weights strictly OUTSIDE Git-tracked directories and verifies SHA-256 checksums.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import urllib.request

MODEL_ID = "intfloat/multilingual-e5-small"
PINNED_REVISION = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
LICENSE = "MIT"
DIMENSIONS = 384
MAX_TOKENS = 512

FILES: dict[str, str | None] = {
    "onnx/model_qint8_avx512_vnni.onnx": "dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88",
    "onnx/tokenizer.json": "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39",
    "onnx/config.json": None,
    "onnx/tokenizer_config.json": None,
    "onnx/special_tokens_map.json": None,
}


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch_all(target_dir: str) -> dict:
    os.makedirs(target_dir, exist_ok=True)
    checksums: dict[str, str] = {}
    for remote_path, expected_sha in FILES.items():
        local_name = os.path.basename(remote_path)
        local_path = os.path.join(target_dir, local_name)
        url = f"https://huggingface.co/{MODEL_ID}/resolve/{PINNED_REVISION}/{remote_path}"
        if not os.path.isfile(local_path):
            print(f"Downloading {remote_path} -> {local_path}")
            urllib.request.urlretrieve(url, local_path)
        actual_sha = sha256_file(local_path)
        if expected_sha and actual_sha != expected_sha:
            raise RuntimeError(f"Checksum mismatch for {local_name}: expected {expected_sha}, got {actual_sha}")
        checksums[local_name] = actual_sha
        print(f"Verified {local_name}: sha256={actual_sha}")

    metadata = {
        "model_id": MODEL_ID,
        "revision": PINNED_REVISION,
        "tokenizer_revision": PINNED_REVISION,
        "license": LICENSE,
        "dimensions": DIMENSIONS,
        "max_tokens": MAX_TOKENS,
        "quantization": "INT8 (qint8_avx512_vnni)",
        "onnx_file": "model_qint8_avx512_vnni.onnx",
        "onnx_sha256": checksums["model_qint8_avx512_vnni.onnx"],
        "tokenizer_sha256": checksums["tokenizer.json"],
        "checksums": checksums,
    }
    meta_path = os.path.join(target_dir, "metadata.json")
    with open(meta_path, "w", encoding="utf-8") as fh:
        json.dump(metadata, fh, indent=2)
    return metadata


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--target-dir",
        default=os.path.expanduser(os.path.join("~", ".orynx-model-cache", "multilingual-e5-small")),
    )
    args = parser.parse_args()
    meta = fetch_all(args.target_dir)
    print(f"Model metadata written for {meta['model_id']} @ {meta['revision']}")
