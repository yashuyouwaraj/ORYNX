from __future__ import annotations

import importlib.util
import pathlib
import tempfile
import unittest
import json

VALIDATOR_PATH = pathlib.Path(__file__).parents[1] / "validate-kubernetes.py"
SPEC = importlib.util.spec_from_file_location("validate_kubernetes", VALIDATOR_PATH)
assert SPEC is not None and SPEC.loader is not None
validator = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(validator)


class StagingValuesValidationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp_dir.cleanup)
        evidence = pathlib.Path(self.temp_dir.name) / "recovery-evidence.json"
        evidence.write_text(json.dumps({
            "postgresBackupVerified": True,
            "redisRecoveryVerified": True,
            "kafkaRecoveryVerified": True,
            "restoreDrillVerified": True,
            "rpo": "operator target",
            "rto": "operator target",
        }), encoding="utf-8")
        host = "staging.example.com"
        origin = f"https://{host}"
        self.values = {
            "STAGING_HOST": host,
            "STAGING_ORIGIN": origin,
            "STAGING_API_BASE_URL": origin,
            "STAGING_WS_BASE_URL": origin,
            "STAGING_GOOGLE_CALLBACK_URL": (
                f"{origin}/api/v1/connectors/oauth/google/callback"
            ),
            "STAGING_FRONTEND_REDIRECT_URL": f"{origin}/integrations",
            "STAGING_STORAGE_CLASS": "single-node-storage",
            "STAGING_POSTGRES_STORAGE_GIB": "5Gi",
            "STAGING_REDIS_STORAGE_GIB": "2Gi",
            "STAGING_KAFKA_STORAGE_GIB": "5Gi",
            "STAGING_RECOVERY_EVIDENCE_FILE": str(evidence),
            "STAGING_REGISTRY_PULL_SECRET": "orynx-registry-pull",
        }
        self.values.update({
            key: f"registry.example.com/orynx/{service}@sha256:{'a' * 64}"
            for key, service in {
                "STAGING_IMAGE_AUTH_SERVICE": "auth-service",
                "STAGING_IMAGE_EXECUTION_SERVICE": "execution-service",
                "STAGING_IMAGE_FRONTEND": "frontend",
                "STAGING_IMAGE_GATEWAY_SERVICE": "gateway-service",
                "STAGING_IMAGE_MEMORY_SERVICE": "memory-service",
                "STAGING_IMAGE_ORCHESTRATOR_SERVICE": "orchestrator-service",
                "STAGING_IMAGE_PLANNING_SERVICE": "planning-service",
                "STAGING_IMAGE_REALTIME_SERVICE": "realtime-service",
            }.items()
        })

    def test_accepts_complete_https_staging_endpoints(self) -> None:
        self.assertEqual([], validator.validate_staging_values(self.values))

    def test_rejects_development_hostnames(self) -> None:
        self.values["STAGING_HOST"] = "orynx.local"
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_insecure_or_mismatched_origins(self) -> None:
        self.values["STAGING_API_BASE_URL"] = "http://staging.example.com"
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_incorrect_oauth_paths(self) -> None:
        self.values["STAGING_GOOGLE_CALLBACK_URL"] = (
            "https://staging.example.com/api/v1/oauth/callback"
        )
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_mutable_image_tags(self) -> None:
        self.values["STAGING_IMAGE_FRONTEND"] = "registry.example.com/orynx/frontend:latest"
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_missing_storage_class(self) -> None:
        self.values["STAGING_STORAGE_CLASS"] = ""
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_placeholder_storage_class(self) -> None:
        self.values["STAGING_STORAGE_CLASS"] = "replace_with_storage_class"
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_invalid_storage_capacity(self) -> None:
        self.values["STAGING_POSTGRES_STORAGE_GIB"] = "5"
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_missing_recovery_evidence(self) -> None:
        self.values["STAGING_RECOVERY_EVIDENCE_FILE"] = str(
            pathlib.Path(self.temp_dir.name) / "missing.json"
        )
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_image_assigned_to_wrong_service(self) -> None:
        self.values["STAGING_IMAGE_AUTH_SERVICE"] = (
            f"registry.example.com/orynx/frontend@sha256:{'a' * 64}"
        )
        self.assertTrue(validator.validate_staging_values(self.values))

    def test_rejects_unknown_secret_settings_without_echoing_values(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            path = pathlib.Path(temp_dir) / "staging-values.env"
            path.write_text("DATABASE_PASSWORD=do-not-echo\n", encoding="utf-8")
            _, errors = validator.parse_staging_values(path)
        self.assertEqual(1, len(errors))
        self.assertIn("DATABASE_PASSWORD", errors[0])
        self.assertNotIn("do-not-echo", errors[0])

    def test_application_endpoints_must_match_staging_overlay(self) -> None:
        env_content = "\n".join(
            (
                f"ORYNX_CORS_ALLOWED_ORIGINS={self.values['STAGING_ORIGIN']}",
                f"WEBSOCKET_ALLOWED_ORIGINS={self.values['STAGING_ORIGIN']}",
                f"NEXT_PUBLIC_API_BASE_URL={self.values['STAGING_API_BASE_URL']}",
                f"NEXT_PUBLIC_WS_BASE_URL={self.values['STAGING_WS_BASE_URL']}",
                f"ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI={self.values['STAGING_GOOGLE_CALLBACK_URL']}",
                f"ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL={self.values['STAGING_FRONTEND_REDIRECT_URL']}",
            )
        )
        with tempfile.TemporaryDirectory() as temp_dir:
            path = pathlib.Path(temp_dir) / ".env.staging"
            path.write_text(env_content, encoding="utf-8")
            self.assertEqual([], validator.validate_application_endpoints(path, self.values))
            path.write_text(env_content.replace("staging.example.com", "different.example.com"), encoding="utf-8")
            errors = validator.validate_application_endpoints(path, self.values)
        self.assertTrue(errors)
        self.assertNotIn("different.example.com", " ".join(errors))


if __name__ == "__main__":
    unittest.main()
