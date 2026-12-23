from __future__ import annotations

import pathlib
import re
import subprocess
import unittest

import yaml

REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
OVERLAY_DIR = REPO_ROOT / "infra" / "kubernetes" / "overlays" / "docker-desktop"
EXPECTED_APP_SERVICES = {
    "auth-service": 8081,
    "orchestrator-service": 8082,
    "planning-service": 8083,
    "execution-service": 8084,
    "realtime-service": 8085,
    "memory-service": 8086,
    "gateway-service": 8080,
    "frontend": 3000,
}
EXPECTED_PVCS = {
    "postgres": "postgres-data",
    "redis": "redis-data",
    "kafka": "kafka-data",
}


class DockerDesktopOverlayTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        proc = subprocess.run(
            ["kubectl", "kustomize", "--load-restrictor=LoadRestrictionsNone", str(OVERLAY_DIR)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"kustomize render failed: {proc.stderr}")
        cls.rendered_text = proc.stdout
        cls.docs = [d for d in yaml.safe_load_all(proc.stdout) if isinstance(d, dict)]

    def _by_kind_name(self, kind: str, name: str) -> dict:
        for doc in self.docs:
            if doc.get("kind") == kind and (doc.get("metadata") or {}).get("name") == name:
                return doc
        self.fail(f"Missing rendered resource {kind}/{name}")

    def test_namespace_labeled_docker_desktop(self) -> None:
        ns = self._by_kind_name("Namespace", "orynx")
        self.assertEqual("docker-desktop", ns["metadata"]["labels"]["orynx.io/environment"])

    def test_no_ingress_hpa_pdb_or_staging_placeholders(self) -> None:
        kinds = {d.get("kind") for d in self.docs}
        self.assertNotIn("Ingress", kinds)
        self.assertNotIn("HorizontalPodAutoscaler", kinds)
        self.assertNotIn("PodDisruptionBudget", kinds)
        self.assertNotRegex(self.rendered_text, r"STAGING_[A-Z_]+_REQUIRED|replace_with_")

    def test_eight_app_deployments_use_immutable_local_images_and_never_pull(self) -> None:
        for svc in EXPECTED_APP_SERVICES:
            dep = self._by_kind_name("Deployment", svc)
            pod_spec = dep["spec"]["template"]["spec"]
            self.assertNotIn("imagePullSecrets", pod_spec)
            container = pod_spec["containers"][0]
            self.assertRegex(
                container["image"],
                rf"^orynx-{re.escape(svc)}@sha256:[0-9a-f]{{64}}$",
            )
            self.assertEqual("Never", container["imagePullPolicy"])

    def test_statefulsets_use_hostpath_and_preserve_pvc_names(self) -> None:
        for sts_name, pvc_name in EXPECTED_PVCS.items():
            sts = self._by_kind_name("StatefulSet", sts_name)
            vct = sts["spec"]["volumeClaimTemplates"][0]
            self.assertEqual(pvc_name, vct["metadata"]["name"])
            self.assertEqual("hostpath", vct["spec"]["storageClassName"])

    def test_local_configmaps_compatible_with_port_forward(self) -> None:
        fe = self._by_kind_name("ConfigMap", "frontend-config")["data"]
        self.assertEqual("http://localhost:8081", fe["NEXT_PUBLIC_API_BASE_URL"])
        self.assertEqual("http://localhost:8081", fe["NEXT_PUBLIC_WS_BASE_URL"])

        gw = self._by_kind_name("ConfigMap", "gateway-service-config")["data"]
        self.assertEqual("false", gw["ORYNX_SECURITY_HSTS_ENABLED"])

        orch = self._by_kind_name("ConfigMap", "orchestrator-service-config")["data"]
        expected_origins = "http://localhost:3000,http://127.0.0.1:3000,http://localhost:3001,http://127.0.0.1:3001"
        self.assertEqual(expected_origins, orch["ORYNX_CORS_ALLOWED_ORIGINS"])
        self.assertEqual(expected_origins, orch["WEBSOCKET_ALLOWED_ORIGINS"])
        self.assertEqual(
            "http://localhost:8081/api/v1/connectors/oauth/google/callback",
            orch["ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI"],
        )
        self.assertEqual("http://localhost:3001/integrations", orch["ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL"])

        rt = self._by_kind_name("ConfigMap", "realtime-service-config")["data"]
        self.assertEqual(expected_origins, rt["ORYNX_WEBSOCKET_ALLOWED_ORIGINS"])

        common = self._by_kind_name("ConfigMap", "orynx-common-config")["data"]
        self.assertEqual("false", common["OTEL_JAVAAGENT_ENABLED"])

    def test_service_ports_match_port_forward_docs(self) -> None:
        readme = (OVERLAY_DIR / "README.md").read_text(encoding="utf-8")
        self.assertIn("kubectl --context=docker-desktop -n orynx port-forward svc/frontend 3000:3000", readme)
        self.assertIn("kubectl --context=docker-desktop -n orynx port-forward svc/gateway-service 8080:8080", readme)
        self.assertIn("/actuator/health/readiness", readme)
        self.assertIn("/actuator/health/liveness", readme)

        for svc, port in EXPECTED_APP_SERVICES.items():
            service_doc = self._by_kind_name("Service", svc)
            ports = [p["port"] for p in service_doc["spec"]["ports"]]
            self.assertIn(port, ports)

    def test_overlay_secret_hygiene(self) -> None:
        for path in OVERLAY_DIR.rglob("*"):
            if not path.is_file():
                continue
            text = path.read_text(encoding="utf-8")
            self.assertNotRegex(text, r"-----BEGIN [A-Z ]*PRIVATE KEY-----")
            self.assertNotRegex(text, r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}")

        env_path = REPO_ROOT / ".env"
        if env_path.exists():
            # Canonical root .env holds active local values only; never commit it.
            self.assertIn("ORYNX_ENV=", env_path.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
