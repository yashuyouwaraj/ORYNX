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

import pathlib
import re
import sys
from typing import Any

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
                docs.append((path, doc))
        except yaml.YAMLError as exc:
            errors.append(f"{path.relative_to(ROOT)}: YAML parse error: {exc}")
    return docs, errors


def main() -> int:
    docs, errors = load_manifests(K8S_DIR)

    namespaces: set[str] = set()
    configmaps: dict[str, dict[str, Any]] = {}
    secrets: set[str] = set()
    workloads: dict[str, dict[str, Any]] = {}  # app.kubernetes.io/name -> info
    deployments: dict[str, dict[str, Any]] = {}
    services: dict[str, dict[str, Any]] = {}
    hpas: list[tuple[pathlib.Path, dict[str, Any]]] = []
    ingresses: list[tuple[pathlib.Path, dict[str, Any]]] = []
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
                if k == "POSTGRES_DB":
                    continue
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
        for rule in (doc.get("spec") or {}).get("rules") or []:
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

    print(
        f"ORYNX Kubernetes manifest validation PASSED: "
        f"{len(docs)} resources validated across {len(workloads)} workloads, "
        f"{len(services)} services, {len(configmaps)} configmaps, "
        f"{len(secrets)} secret templates, {len(hpas)} HPAs, "
        f"{len(ingresses)} ingresses, {len(netpols)} network policies."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
