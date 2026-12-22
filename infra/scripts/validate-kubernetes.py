#!/usr/bin/env python3
"""
Step 73: Validates ORYNX Kubernetes manifests under infra/kubernetes/ for:
  1. Valid YAML syntax and required Kubernetes metadata (apiVersion, kind, name, namespace).
  2. Internal consistency of Service selectors & targetPorts against Deployments/StatefulSets.
  3. ConfigMap and Secret reference integrity (envFrom / valueFrom).
  4. Secret hygiene (no real PEM private keys, JWTs, or non-placeholder secret values).
  5. HPA targets exist and declare resources.requests.cpu.
  6. Ingress exposes only edge services (frontend, gateway-service) and never metrics/datastores.
  7. NetworkPolicy podSelectors match real workloads in namespace orynx.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
from typing import Any
from urllib.parse import urlsplit

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
K8S_DIR = ROOT / "infra" / "kubernetes"

ALLOWED_INGRESS_SERVICES = {"frontend", "gateway-service"}
SERVICE_DOCKERFILES = {
    "auth-service": ROOT / "services" / "auth-service" / "Dockerfile",
    "planning-service": ROOT / "services" / "planning-service" / "Dockerfile",
    "orchestrator-service": ROOT / "services" / "orchestrator-service" / "Dockerfile",
    "execution-service": ROOT / "services" / "execution-service" / "Dockerfile",
    "gateway-service": ROOT / "services" / "gateway-service" / "Dockerfile",
    "realtime-service": ROOT / "services" / "realtime-service" / "Dockerfile",
    "frontend": ROOT / "frontend" / "Dockerfile",
}
FORBIDDEN_SECRET_PATTERNS = [
    re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    re.compile(r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}"),
]
STAGING_IMAGE_SERVICES = {
    "STAGING_IMAGE_AUTH_SERVICE": "auth-service",
    "STAGING_IMAGE_EXECUTION_SERVICE": "execution-service",
    "STAGING_IMAGE_FRONTEND": "frontend",
    "STAGING_IMAGE_GATEWAY_SERVICE": "gateway-service",
    "STAGING_IMAGE_MEMORY_SERVICE": "memory-service",
    "STAGING_IMAGE_ORCHESTRATOR_SERVICE": "orchestrator-service",
    "STAGING_IMAGE_PLANNING_SERVICE": "planning-service",
    "STAGING_IMAGE_REALTIME_SERVICE": "realtime-service",
}
STAGING_IMAGE_KEYS = set(STAGING_IMAGE_SERVICES)
STAGING_VALUE_KEYS = {
    "STAGING_HOST",
    "STAGING_ORIGIN",
    "STAGING_API_BASE_URL",
    "STAGING_WS_BASE_URL",
    "STAGING_GOOGLE_CALLBACK_URL",
    "STAGING_FRONTEND_REDIRECT_URL",
    "STAGING_STORAGE_CLASS",
    "STAGING_POSTGRES_STORAGE_GIB",
    "STAGING_REDIS_STORAGE_GIB",
    "STAGING_KAFKA_STORAGE_GIB",
    "STAGING_RECOVERY_EVIDENCE_FILE",
    "STAGING_REGISTRY_PULL_SECRET",
} | STAGING_IMAGE_KEYS
DEV_HOSTS = {"localhost", "127.0.0.1", "orynx.local"}


def parse_staging_values(path: pathlib.Path) -> tuple[dict[str, str], list[str]]:
    values: dict[str, str] = {}
    errors: list[str] = []
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return {}, [f"Cannot read staging values file: {path.name}"]

    for line_number, line in enumerate(lines, start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key, separator, value = stripped.partition("=")
        if not separator or not key or not value:
            errors.append(f"{path.name}:{line_number}: expected KEY=VALUE")
            continue
        if key not in STAGING_VALUE_KEYS:
            errors.append(f"{path.name}:{line_number}: unsupported setting '{key}'")
            continue
        if key in values:
            errors.append(f"{path.name}:{line_number}: duplicate setting '{key}'")
            continue
        values[key] = value
    return values, errors


def validate_staging_values(values: dict[str, str]) -> list[str]:
    errors: list[str] = []
    missing = STAGING_VALUE_KEYS - values.keys()
    for key in sorted(missing):
        errors.append(f"staging values: missing required setting '{key}'")
    if missing:
        return errors

    storage_class = values["STAGING_STORAGE_CLASS"]
    if (
        storage_class.startswith("replace_with_")
        or not re.fullmatch(r"[a-z0-9](?:[-a-z0-9]*[a-z0-9])?", storage_class)
        or len(storage_class) > 253
    ):
        errors.append("staging values: STAGING_STORAGE_CLASS must be an approved Kubernetes StorageClass name")

    pull_secret = values["STAGING_REGISTRY_PULL_SECRET"]
    if (
        pull_secret.startswith("replace_with_")
        or not re.fullmatch(r"[a-z0-9](?:[-a-z0-9]*[a-z0-9])?", pull_secret)
        or len(pull_secret) > 253
    ):
        errors.append(
            "staging values: STAGING_REGISTRY_PULL_SECRET must be an approved Kubernetes Secret name"
        )

    for key in (
        "STAGING_POSTGRES_STORAGE_GIB",
        "STAGING_REDIS_STORAGE_GIB",
        "STAGING_KAFKA_STORAGE_GIB",
    ):
        match = re.fullmatch(r"([1-9][0-9]*)Gi", values[key])
        if not match:
            errors.append(f"staging values: {key} must be an integer Gi capacity such as 5Gi")

    evidence = values["STAGING_RECOVERY_EVIDENCE_FILE"]
    if evidence.startswith("replace_with_") or not pathlib.Path(evidence).is_absolute():
        errors.append(
            "staging values: STAGING_RECOVERY_EVIDENCE_FILE must be an absolute read-only recovery evidence JSON path"
        )
    else:
        evidence_path = pathlib.Path(evidence)
        if not evidence_path.is_file():
            errors.append(
                "staging values: STAGING_RECOVERY_EVIDENCE_FILE must identify an existing operator-provided evidence file"
            )
        else:
            try:
                import json
                document = json.loads(evidence_path.read_text(encoding="utf-8"))
                if not isinstance(document, dict):
                    raise ValueError("expected object")
                required = ("postgresBackupVerified", "redisRecoveryVerified", "kafkaRecoveryVerified",
                            "restoreDrillVerified", "rpo", "rto")
                missing_evidence = [key for key in required if key not in document]
                if missing_evidence:
                    errors.append(
                        "staging values: recovery evidence missing: " + ", ".join(sorted(missing_evidence))
                    )
                if any(document.get(key) is not True for key in
                       ("postgresBackupVerified", "redisRecoveryVerified", "kafkaRecoveryVerified",
                        "restoreDrillVerified")):
                    errors.append(
                        "staging values: recovery evidence must verify PostgreSQL, Redis, Kafka, and restore drill"
                    )
            except (OSError, json.JSONDecodeError, ValueError):
                errors.append(
                    "staging values: recovery evidence file must contain valid operator-provided JSON"
                )

    host = values["STAGING_HOST"]
    if (
        len(host) > 253
        or not re.fullmatch(r"(?i)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", host)
        or host != host.lower()
        or host.lower() in DEV_HOSTS
        or host.lower().endswith((".local", ".test", ".invalid", ".example"))
    ):
        errors.append("staging values: STAGING_HOST must be an operator-owned public DNS hostname")
        return errors

    origin = f"https://{host}"
    for key in ("STAGING_ORIGIN", "STAGING_API_BASE_URL", "STAGING_WS_BASE_URL"):
        if values[key] != origin:
            errors.append(f"staging values: {key} must equal the HTTPS origin for STAGING_HOST")

    expected_urls = {
        "STAGING_GOOGLE_CALLBACK_URL": f"{origin}/api/v1/connectors/oauth/google/callback",
        "STAGING_FRONTEND_REDIRECT_URL": f"{origin}/integrations",
    }
    for key, expected in expected_urls.items():
        value = values[key]
        try:
            parsed = urlsplit(value)
            valid_https = (
                parsed.scheme == "https"
                and parsed.hostname == host
                and parsed.username is None
                and parsed.password is None
                and parsed.port in (None, 443)
                and not parsed.query
                and not parsed.fragment
            )
        except ValueError:
            valid_https = False
        if not valid_https or value != expected:
            errors.append(f"staging values: {key} must use its exact HTTPS callback path")
    for key, service in STAGING_IMAGE_SERVICES.items():
        image_name = values[key].split("@sha256:", 1)[0]
        if (
            not re.fullmatch(r"[a-z0-9][a-z0-9._:/-]*@sha256:[0-9a-f]{64}", values[key])
            or not image_name.endswith(f"/orynx/{service}")
        ):
            errors.append(f"staging values: {key} must be an immutable sha256 image reference")
    return errors


def validate_application_endpoints(path: pathlib.Path, staging_values: dict[str, str]) -> list[str]:
    env_keys = {
        "ORYNX_CORS_ALLOWED_ORIGINS": "STAGING_ORIGIN",
        "WEBSOCKET_ALLOWED_ORIGINS": "STAGING_ORIGIN",
        "NEXT_PUBLIC_API_BASE_URL": "STAGING_API_BASE_URL",
        "NEXT_PUBLIC_WS_BASE_URL": "STAGING_WS_BASE_URL",
        "ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI": "STAGING_GOOGLE_CALLBACK_URL",
        "ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL": "STAGING_FRONTEND_REDIRECT_URL",
    }
    found: dict[str, str] = {}
    errors: list[str] = []
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return [f"Cannot read application environment file: {path.name}"]

    for line_number, line in enumerate(lines, start=1):
        key, separator, value = line.strip().partition("=")
        if not separator or key not in env_keys:
            continue
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        if key in found:
            errors.append(f"{path.name}:{line_number}: duplicate endpoint setting '{key}'")
        found[key] = value
    for key, staging_key in env_keys.items():
        if key not in found:
            errors.append(f"{path.name}: missing endpoint setting '{key}'")
        elif staging_values.get(staging_key) != found[key]:
            errors.append(f"{path.name}: '{key}' does not match the Kubernetes staging endpoint")
    return errors


def load_manifests(k8s_dir: pathlib.Path) -> tuple[list[tuple[pathlib.Path, dict[str, Any]]], list[str]]:
    errors: list[str] = []
    docs: list[tuple[pathlib.Path, dict[str, Any]]] = []
    yaml_files = sorted(k8s_dir.rglob("*.yaml"))
    if not yaml_files:
        errors.append(f"No YAML manifests found under {k8s_dir}")
        return docs, errors

    for path in yaml_files:
        raw = path.read_text(encoding="utf-8")
        for pat in FORBIDDEN_SECRET_PATTERNS:
            if pat.search(raw):
                errors.append(f"{path.relative_to(ROOT)}: contains forbidden secret/key material")
        try:
            for idx, doc in enumerate(yaml.safe_load_all(raw)):
                if doc is None:
                    continue
                if not isinstance(doc, dict):
                    errors.append(f"{path.relative_to(ROOT)} doc#{idx}: expected mapping")
                    continue
                relative_parts = path.relative_to(k8s_dir).parts
                if (
                    path.name == "kustomization.yaml"
                    or "optional-cert-manager" in relative_parts
                    or "overlays" in relative_parts
                ):
                    continue
                docs.append((path, doc))
        except yaml.YAMLError as exc:
            errors.append(f"{path.relative_to(ROOT)}: YAML parse error: {exc}")
    return docs, errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate ORYNX Kubernetes staging manifests offline.")
    parser.add_argument("--staging-values", type=pathlib.Path, help="Validate operator-supplied public staging endpoints.")
    parser.add_argument("--application-env", type=pathlib.Path, help="Check public endpoint parity with .env.staging.")
    args = parser.parse_args()

    docs, errors = load_manifests(K8S_DIR)
    kustomization_path = K8S_DIR / "kustomization.yaml"
    try:
        kustomization = yaml.safe_load(kustomization_path.read_text(encoding="utf-8")) or {}
        if not isinstance(kustomization, dict):
            errors.append("kustomization.yaml: expected a mapping")
            resources = []
        else:
            resources = kustomization.get("resources") or []
        if any("15-secrets.template.yaml" in str(resource) for resource in resources):
            errors.append("kustomization.yaml: placeholder Secret templates must not be deployed")
        if any("optional-cert-manager" in str(resource) for resource in resources):
            errors.append("kustomization.yaml: optional cert-manager resources must remain opt-in")
    except (OSError, yaml.YAMLError):
        errors.append("kustomization.yaml: missing or invalid Kustomize configuration")

    values_path = args.staging_values
    if values_path is None:
        default_values = K8S_DIR / "staging" / "staging-values.env"
        values_path = default_values if default_values.exists() else None
    if values_path is not None:
        values, values_errors = parse_staging_values(values_path)
        errors.extend(values_errors)
        errors.extend(validate_staging_values(values))
        if args.application_env is not None:
            errors.extend(validate_application_endpoints(args.application_env, values))
    elif args.application_env is not None:
        errors.append("--application-env requires --staging-values")

    namespaces: set[str] = set()
    configmaps: dict[str, dict[str, Any]] = {}
    secrets: set[str] = set()
    workloads: dict[str, dict[str, Any]] = {}  # app.kubernetes.io/name -> info
    deployments: dict[str, dict[str, Any]] = {}
    services: dict[str, dict[str, Any]] = {}
    hpas: list[tuple[pathlib.Path, dict[str, Any]]] = []
    ingresses: list[tuple[pathlib.Path, dict[str, Any]]] = []
    pdbs: list[tuple[pathlib.Path, dict[str, Any]]] = []
    netpols: list[tuple[pathlib.Path, dict[str, Any]]] = []
    seen_resources: dict[tuple[str, str], pathlib.Path] = {}

    for path, doc in docs:
        rel = path.relative_to(ROOT)
        api_version = doc.get("apiVersion")
        kind = doc.get("kind")
        meta = doc.get("metadata") or {}
        name = meta.get("name")
        ns = meta.get("namespace")

        if not api_version or not kind or not name:
            errors.append(f"{rel}: missing apiVersion, kind, or metadata.name")
            continue

        resource_key = (str(kind), str(name))
        if resource_key in seen_resources:
            first_rel = seen_resources[resource_key].relative_to(ROOT)
            errors.append(f"{rel} ({kind}/{name}): duplicate resource already defined in {first_rel}")
            continue
        seen_resources[resource_key] = path

        if kind == "Namespace":
            namespaces.add(name)
            continue

        if ns != "orynx":
            errors.append(f"{rel} ({kind}/{name}): expected namespace 'orynx', got {ns!r}")

        if kind == "ConfigMap":
            configmaps[name] = doc.get("data") or {}
        elif kind == "Secret":
            secrets.add(name)
            if not path.name.endswith(".template.yaml"):
                errors.append(f"{rel} ({kind}/{name}): Secret manifests must use *.template.yaml")
            for k, v in (doc.get("stringData") or {}).items():
                if not isinstance(v, str) or not v.startswith("REPLACE_WITH_"):
                    errors.append(
                        f"{rel} (Secret/{name}): key '{k}' must use a REPLACE_WITH_* placeholder"
                    )
        elif kind in ("Deployment", "StatefulSet"):
            spec = doc.get("spec") or {}
            template = spec.get("template") or {}
            pod_labels = (template.get("metadata") or {}).get("labels") or {}
            selector_labels = (spec.get("selector") or {}).get("matchLabels") or {}
            app_name = selector_labels.get("app.kubernetes.io/name")
            if not app_name or pod_labels.get("app.kubernetes.io/name") != app_name:
                errors.append(f"{rel} ({kind}/{name}): selector/template app.kubernetes.io/name mismatch")

            containers = (template.get("spec") or {}).get("containers") or []
            if not containers:
                errors.append(f"{rel} ({kind}/{name}): no containers defined")
            ports: dict[str, int] = {}
            has_cpu_request = False
            for c in containers:
                for p in c.get("ports") or []:
                    if p.get("name") and p.get("containerPort"):
                        ports[p["name"]] = int(p["containerPort"])
                res = c.get("resources") or {}
                reqs = res.get("requests") or {}
                lims = res.get("limits") or {}
                if reqs.get("cpu"):
                    has_cpu_request = True
                if not reqs.get("memory") or not lims.get("memory") or not lims.get("cpu"):
                    errors.append(f"{rel} ({kind}/{name}): container '{c.get('name')}' missing requests/limits")
                if not c.get("readinessProbe") or not c.get("livenessProbe"):
                    errors.append(f"{rel} ({kind}/{name}): container '{c.get('name')}' missing readiness/liveness probe")
                if not c.get("startupProbe"):
                    errors.append(f"{rel} ({kind}/{name}): container '{c.get('name')}' missing startup probe")
                for probe_key in ("startupProbe", "readinessProbe", "livenessProbe"):
                    probe = c.get(probe_key) or {}
                    http_get = probe.get("httpGet")
                    if isinstance(http_get, dict):
                        p_port = http_get.get("port")
                        if isinstance(p_port, str) and p_port not in ports:
                            errors.append(
                                f"{rel} ({kind}/{name}): {probe_key}.httpGet.port '{p_port}' not found on container"
                            )

            pod_sc = (template.get("spec") or {}).get("securityContext") or {}
            if (template.get("spec") or {}).get("automountServiceAccountToken") is not False:
                errors.append(f"{rel} ({kind}/{name}): service-account token automount must be disabled")
            if app_name in SERVICE_DOCKERFILES and SERVICE_DOCKERFILES[app_name].exists():
                df_text = SERVICE_DOCKERFILES[app_name].read_text(encoding="utf-8")
                user_matches = re.findall(r"^\s*USER\s+(\S+)", df_text, flags=re.MULTILINE)
                last_user = user_matches[-1] if user_matches else ""
                is_numeric_user = bool(re.match(r"^\d+(?::\d+)?$", last_user))
                if pod_sc.get("runAsNonRoot") is True and pod_sc.get("runAsUser") is None and not is_numeric_user:
                    errors.append(
                        f"{rel} ({kind}/{name}): runAsNonRoot=true without runAsUser conflicts with non-numeric Dockerfile USER '{last_user}'"
                    )

            info = {
                "kind": kind,
                "name": name,
                "path": rel,
                "labels": pod_labels,
                "ports": ports,
                "containers": containers,
                "has_cpu_request": has_cpu_request,
            }
            if app_name:
                workloads[app_name] = info
            if kind == "Deployment":
                deployments[name] = info
        elif kind == "Service":
            services[name] = {"path": rel, "doc": doc}
        elif kind == "HorizontalPodAutoscaler":
            hpas.append((rel, doc))
        elif kind == "Ingress":
            ingresses.append((rel, doc))
        elif kind == "PodDisruptionBudget":
            pdbs.append((rel, doc))
        elif kind == "NetworkPolicy":
            netpols.append((rel, doc))

    if "orynx" not in namespaces:
        errors.append("Namespace 'orynx' is not defined")

    # Verify ConfigMap & Secret references on all workloads
    for app_name, info in workloads.items():
        for c in info["containers"]:
            for ef in c.get("envFrom") or []:
                cm_ref = (ef.get("configMapRef") or {}).get("name")
                sec_ref = (ef.get("secretRef") or {}).get("name")
                if cm_ref and cm_ref not in configmaps:
                    errors.append(f"{info['path']}: missing ConfigMap '{cm_ref}'")
                if sec_ref and sec_ref not in secrets:
                    errors.append(f"{info['path']}: missing Secret template '{sec_ref}'")

    # Verify Service selectors & ports
    for svc_name, entry in services.items():
        spec = entry["doc"].get("spec") or {}
        sel = spec.get("selector") or {}
        app_name = sel.get("app.kubernetes.io/name")
        if app_name not in workloads:
            errors.append(f"{entry['path']} (Service/{svc_name}): selector app '{app_name}' has no matching workload")
            continue
        wl_ports = workloads[app_name]["ports"]
        for sp in spec.get("ports") or []:
            tp = sp.get("targetPort")
            if isinstance(tp, str) and tp not in wl_ports:
                errors.append(
                    f"{entry['path']} (Service/{svc_name}): targetPort '{tp}' not found on workload '{app_name}'"
                )

    # Verify HPAs target existing Deployments with CPU requests
    for rel, doc in hpas:
        ref = (doc.get("spec") or {}).get("scaleTargetRef") or {}
        target_name = ref.get("name")
        if ref.get("kind") != "Deployment" or target_name not in deployments:
            errors.append(f"{rel}: HPA target '{ref.get('kind')}/{target_name}' does not exist")
        elif not deployments[target_name]["has_cpu_request"]:
            errors.append(f"{rel}: HPA target Deployment/{target_name} lacks resources.requests.cpu")

    # Verify Ingress exposes ONLY allowed edge services and never port 9100
    for rel, doc in ingresses:
        spec = doc.get("spec") or {}
        rules = spec.get("rules") or []
        annotations = (doc.get("metadata") or {}).get("annotations") or {}
        tls = spec.get("tls") or []
        if not tls or len(tls) != len(rules):
            errors.append(f"{rel}: HTTPS TLS hosts must be configured for every ingress host")
        for tls_entry in tls:
            if tls_entry.get("secretName") != "orynx-staging-tls":
                errors.append(f"{rel}: TLS must reference the operator-provisioned Secret 'orynx-staging-tls'")
        if annotations.get("nginx.ingress.kubernetes.io/ssl-redirect") != "true":
            errors.append(f"{rel}: HTTP-to-HTTPS redirection must be enabled")
        if annotations.get("nginx.ingress.kubernetes.io/force-ssl-redirect") != "true":
            errors.append(f"{rel}: HTTPS redirection must be enforced")
        for rule in rules:
            host = str(rule.get("host") or "")
            if "orynx.local" in host.lower() or host in DEV_HOSTS or ".local" in host.lower():
                errors.append(f"{rel}: development hostname is not allowed")
            if host != "STAGING_HOST_REQUIRED":
                errors.append(f"{rel}: ingress host must remain an explicit staging placeholder before rendering")
            for p in ((rule.get("http") or {}).get("paths") or []):
                backend_svc = ((p.get("backend") or {}).get("service") or {})
                svc_name = backend_svc.get("name")
                svc_port = backend_svc.get("port") or {}
                if svc_name not in services:
                    errors.append(f"{rel}: Ingress backend Service '{svc_name}' not found")
                if svc_name not in ALLOWED_INGRESS_SERVICES:
                    errors.append(f"{rel}: Ingress must not expose non-edge Service '{svc_name}'")
                if svc_port.get("name") == "metrics" or svc_port.get("number") == 9100:
                    errors.append(f"{rel}: Ingress must not expose metrics port 9100")
                service = services.get(svc_name)
                service_ports = ((service or {}).get("doc", {}).get("spec") or {}).get("ports") or []
                if not any(
                    (svc_port.get("name") and service_port.get("name") == svc_port["name"])
                    or (svc_port.get("number") and service_port.get("port") == svc_port["number"])
                    for service_port in service_ports
                ):
                    errors.append(f"{rel}: Ingress backend port does not exist on Service '{svc_name}'")
        paths = {
            entry.get("path"): (((entry.get("backend") or {}).get("service") or {}).get("name"))
            for rule in rules
            for entry in ((rule.get("http") or {}).get("paths") or [])
        }
        if paths != {"/api": "gateway-service", "/ws": "gateway-service", "/": "frontend"}:
            errors.append(f"{rel}: frontend, API, and WebSocket routes do not match the staging edge contract")
        tls_hosts = {host for entry in tls for host in entry.get("hosts", [])}
        rule_hosts = {rule.get("host") for rule in rules}
        if tls_hosts != rule_hosts:
            errors.append(f"{rel}: TLS hosts must exactly match ingress rule hosts")

    for rel, doc in pdbs:
        spec = doc.get("spec") or {}
        selector = ((spec.get("selector") or {}).get("matchLabels") or {}).get("app.kubernetes.io/name")
        if selector != "gateway-service" or spec.get("minAvailable") != 1:
            errors.append(f"{rel}: PodDisruptionBudget must preserve one gateway replica")

    for cm_name, keys in {
        "orchestrator-service-config": (
            "ORYNX_CORS_ALLOWED_ORIGINS",
            "WEBSOCKET_ALLOWED_ORIGINS",
            "ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI",
            "ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL",
        ),
        "realtime-service-config": ("ORYNX_WEBSOCKET_ALLOWED_ORIGINS",),
        "frontend-config": ("NEXT_PUBLIC_API_BASE_URL", "NEXT_PUBLIC_WS_BASE_URL"),
        "gateway-service-config": ("ORYNX_SECURITY_HSTS_ENABLED",),
    }.items():
        config = configmaps.get(cm_name) or {}
        for key in keys:
            if key not in config:
                errors.append(f"{cm_name}: missing staging endpoint setting '{key}'")
    if (configmaps.get("orchestrator-service-config") or {}).get("ORYNX_AUTH_BOOTSTRAP_ENABLED") == "true":
        errors.append("orchestrator-service-config: administrator bootstrap must be disabled")
    if "POSTGRES_DB" not in (configmaps.get("postgres-config") or {}):
        errors.append("postgres-config: non-secret POSTGRES_DB must be stored in a ConfigMap")
    auth_config = configmaps.get("auth-service-config") or {}
    if auth_config.get("ORYNX_AUTH_BOOTSTRAP_ENABLED") != "false":
        errors.append("auth-service-config: administrator bootstrap must be disabled")
    if (configmaps.get("gateway-service-config") or {}).get("ORYNX_SECURITY_HSTS_ENABLED") != "true":
        errors.append("gateway-service-config: HSTS must be enabled for HTTPS staging")

    # Verify metrics bind address when internal Prometheus metrics are enabled
    common_cm = configmaps.get("orynx-common-config") or {}
    if common_cm.get("ORYNX_OBSERVABILITY_METRICS_ENABLED") == "true":
        bind_addr = common_cm.get("ORYNX_OBSERVABILITY_METRICS_BIND_ADDRESS")
        net_prefix = common_cm.get("ORYNX_OBSERVABILITY_METRICS_NETWORK_PREFIX")
        if not bind_addr and not net_prefix:
            errors.append(
                "orynx-common-config: ORYNX_OBSERVABILITY_METRICS_ENABLED=true requires "
                "ORYNX_OBSERVABILITY_METRICS_BIND_ADDRESS or ORYNX_OBSERVABILITY_METRICS_NETWORK_PREFIX"
            )

    # Verify NetworkPolicy podSelectors and peer selectors match known workloads (or {} for namespace-wide policies)
    for rel, doc in netpols:
        spec = doc.get("spec") or {}
        sel = (spec.get("podSelector") or {}).get("matchLabels") or {}
        app_name = sel.get("app.kubernetes.io/name")
        if app_name and app_name not in workloads:
            errors.append(f"{rel}: NetworkPolicy selector '{app_name}' has no matching workload")
        for rule in spec.get("ingress") or []:
            for peer in rule.get("from") or []:
                peer_app = ((peer.get("podSelector") or {}).get("matchLabels") or {}).get("app.kubernetes.io/name")
                if peer_app and peer_app not in workloads:
                    errors.append(f"{rel}: NetworkPolicy ingress peer '{peer_app}' has no matching workload")
        for rule in spec.get("egress") or []:
            for peer in rule.get("to") or []:
                peer_app = ((peer.get("podSelector") or {}).get("matchLabels") or {}).get("app.kubernetes.io/name")
                if peer_app and peer_app not in workloads:
                    errors.append(f"{rel}: NetworkPolicy egress peer '{peer_app}' has no matching workload")

    if errors:
        print("ORYNX Kubernetes manifest validation FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    rendered_status = (
        f"validated {len(STAGING_VALUE_KEYS)} staging endpoint values from {values_path.name}"
        if values_path is not None
        else "operator staging values absent; rendered endpoint validation not tested"
    )
    print(
        f"ORYNX Kubernetes manifest validation PASSED: "
        f"{len(docs)} resources validated across {len(workloads)} workloads, "
        f"{len(services)} services, {len(configmaps)} configmaps, "
        f"{len(secrets)} secret templates, {len(hpas)} HPAs, "
        f"{len(ingresses)} ingresses, {len(pdbs)} PDBs, "
        f"{len(netpols)} network policies; {rendered_status}."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
