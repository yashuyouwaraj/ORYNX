from __future__ import annotations

import hashlib
import os
import pathlib
import re
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
CANONICAL_ENV = REPO_ROOT / ".env"
SECRETS_DIR = pathlib.Path(os.environ.get("USERPROFILE", str(pathlib.Path.home()))) / ".orynx" / "secrets"
FORBIDDEN_TEMPLATES = (
    ".env.example",
    ".env.master.example",
    ".env.staging.example",
    ".env.docker-desktop",
    ".env.staging",
)
ISOLATED_SECRETS = (
    "POSTGRES_PASSWORD",
    "SPRING_DATASOURCE_PASSWORD",
    "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM",
    "ORYNX_SECRETS_MASTER_KEY",
    "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN",
    "ORYNX_CONNECTORS_OAUTH_STATE_SECRET",
)


def parse_keys(path: pathlib.Path) -> dict[str, str]:
    data: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, val = line.partition("=")
        key = key.strip()
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
            val = val[1:-1]
        data[key] = val
    return data


def sha256(val: str) -> str:
    return hashlib.sha256(val.encode("utf-8")).hexdigest()


class CanonicalEnvTests(unittest.TestCase):
    def test_no_duplicate_env_templates_in_repo_root(self) -> None:
        for name in FORBIDDEN_TEMPLATES:
            self.assertFalse(
                (REPO_ROOT / name).exists(),
                f"Redundant env file still exists in repo root: {name}",
            )
        self.assertFalse(
            (REPO_ROOT / "infra" / "kubernetes" / "overlays" / "docker-desktop" / "local-env.example").exists(),
            "Obsolete local-env.example still exists",
        )

    def test_canonical_env_exists_with_metadata_and_profile_selector(self) -> None:
        if not CANONICAL_ENV.exists():
            self.skipTest("Canonical untracked .env not present (CI runner)")
        lines = CANONICAL_ENV.read_text(encoding="utf-8").splitlines()
        keys = parse_keys(CANONICAL_ENV)
        self.assertIn("ORYNX_ENV", keys)
        self.assertIn(keys["ORYNX_ENV"], {"local", "docker-desktop", "staging", "production"})
        for idx, raw in enumerate(lines):
            stripped = raw.strip()
            if not stripped or stripped.startswith("#") or "=" not in stripped:
                continue
            self.assertGreater(idx, 0, f"Missing metadata comment above {stripped.split('=')[0]}")
            meta = lines[idx - 1].strip()
            for field in ("Purpose:", "Required:", "Default:", "Format:", "Envs:", "Sensitive:"):
                self.assertIn(field, meta, f"Line {idx + 1} missing '{field}' in metadata comment")

    def test_isolated_external_secrets_have_no_collisions_or_local_urls_in_staging(self) -> None:
        dd_path = SECRETS_DIR / "docker-desktop.secrets.env"
        stg_path = SECRETS_DIR / "staging.secrets.env"
        if not (dd_path.exists() and stg_path.exists()):
            self.skipTest("External secret store not present on this machine")

        dd_vals = parse_keys(dd_path)
        stg_vals = parse_keys(stg_path)
        for key in ISOLATED_SECRETS:
            if dd_vals.get(key) and stg_vals.get(key):
                self.assertNotEqual(
                    sha256(dd_vals[key]),
                    sha256(stg_vals[key]),
                    f"Secret reuse detected between docker-desktop and staging for {key}",
                )

        stg_active = "\n".join(
            line for line in stg_path.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.strip().startswith("#") and not line.strip().startswith("ORYNX_ENV=")
        )
        self.assertIsNone(re.search(r"localhost|127\.0\.0\.1|docker-desktop", stg_active))


if __name__ == "__main__":
    unittest.main()
