#!/usr/bin/env python3
"""Static validator for ORYNX Kubernetes NetworkPolicy manifests (WS-5E).

Validates YAML syntax, namespace scoping, selector-to-workload label matching,
required internal dependency egress, DNS tightening, OTLP export, and
negative egress constraints (no unrestricted 0.0.0.0/0, metadata/RFC1918 blocked,
port 80 disallowed on execution-service).
Does NOT connect to or require a live Kubernetes cluster.
"""
from __future__ import annotations

import pathlib
import sys
import yaml

REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
K8S_ROOT = REPO_ROOT / "infra" / "kubernetes"

REQUIRED_EXCEPT_CIDRS = {
    "0.0.0.0/8",
    "10.0.0.0/8",
    "100.64.0.0/10",
    "127.0.0.0/8",
    "169.254.0.0/16",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "224.0.0.0/4",
    "240.0.0.0/4",
}


def load_docs(paths: list[pathlib.Path]) -> list[dict]:
    docs: list[dict] = []
    for p in paths:
        for d in yaml.safe_load_all(p.read_text(encoding="utf-8")):
            if isinstance(d, dict):
                d["_source"] = str(p.relative_to(REPO_ROOT))
                docs.append(d)
    return docs


def labels_match(selector: dict, labels: dict) -> bool:
    return all(labels.get(k) == v for k, v in (selector or {}).items())


def main() -> int:
    errors: list[str] = []
    yaml_files = sorted(K8S_ROOT.rglob("*.yaml"))
    if not yaml_files:
        print("FAIL: no YAML files found under infra/kubernetes", file=sys.stderr)
        return 1

    docs = load_docs(yaml_files)
    workloads: dict[str, dict] = {}
    policies: dict[str, dict] = {}
    services: dict[str, dict] = {}

    for d in docs:
        kind = d.get("kind")
        meta = d.get("metadata") or {}
        name = meta.get("name")
        ns = meta.get("namespace")
        if kind in {"Deployment", "StatefulSet"} and name:
            # Skip strategic-merge overlay patches (they omit template labels)
            if "overlays" in pathlib.Path(d["_source"]).parts:
                continue
            pod_labels = ((d.get("spec") or {}).get("template") or {}).get("metadata", {}).get("labels") or {}
            workloads[name] = {"ns": ns, "labels": pod_labels, "source": d["_source"]}
        elif kind == "Service" and name:
            services[name] = {"ns": ns, "ports": (d.get("spec") or {}).get("ports") or []}
        elif kind == "NetworkPolicy" and name:
            if d.get("apiVersion") != "networking.k8s.io/v1":
                errors.append(f"{name}: expected apiVersion networking.k8s.io/v1")
            if ns != "orynx":
                errors.append(f"{name}: expected namespace 'orynx', got {ns!r}")
            policies[name] = d

    # 1. default-deny-all selects all pods for Ingress & Egress
    deny = policies.get("default-deny-all")
    if not deny:
        errors.append("missing default-deny-all NetworkPolicy")
    else:
        spec = deny.get("spec") or {}
        if spec.get("podSelector") != {}:
            errors.append("default-deny-all must select {} (all pods)")
        if set(spec.get("policyTypes") or []) != {"Ingress", "Egress"}:
            errors.append("default-deny-all must specify Ingress and Egress")

    # 2. Every workload-specific NetworkPolicy selector must match at least 1 real workload and only its target
    for pol_name, pol in policies.items():
        if pol_name in {"default-deny-all", "allow-dns-and-observability", "allow-cert-manager-http01"}:
            continue
        match_labels = ((pol.get("spec") or {}).get("podSelector") or {}).get("matchLabels") or {}
        if not match_labels:
            errors.append(f"{pol_name}: missing podSelector.matchLabels")
            continue
        matched = [wn for wn, w in workloads.items() if labels_match(match_labels, w["labels"])]
        if len(matched) != 1:
            errors.append(f"{pol_name}: selector {match_labels} matched {matched}, expected exactly 1 workload")

    # 3. Verify allow-dns-and-observability tightens DNS to k8s-app=kube-dns on UDP/TCP 53
    dns_pol = policies.get("allow-dns-and-observability")
    if not dns_pol:
        errors.append("missing allow-dns-and-observability NetworkPolicy")
    else:
        dns_ok = False
        otlp_ports: set[int] = set()
        for rule in (dns_pol.get("spec") or {}).get("egress") or []:
            tos = rule.get("to") or []
            ports = {(p.get("protocol"), p.get("port")) for p in (rule.get("ports") or [])}
            for t in tos:
                ns_lbl = ((t.get("namespaceSelector") or {}).get("matchLabels") or {}).get("kubernetes.io/metadata.name")
                pod_lbl = ((t.get("podSelector") or {}).get("matchLabels") or {}).get("k8s-app")
                if ns_lbl == "kube-system" and pod_lbl == "kube-dns" and {("UDP", 53), ("TCP", 53)}.issubset(ports):
                    dns_ok = True
                if ns_lbl == "monitoring":
                    otlp_ports.update(p for proto, p in ports if proto == "TCP")
        if not dns_ok:
            errors.append("allow-dns-and-observability must restrict DNS egress to kube-system + k8s-app=kube-dns TCP/UDP 53")
        if not {4317, 4318}.issubset(otlp_ports):
            errors.append("allow-dns-and-observability must permit OTLP TCP 4317/4318 to monitoring")

    # 4. Verify execution-service-netpol required internal dependencies + port 443-only public egress
    exec_pol = policies.get("execution-service-netpol")
    if not exec_pol:
        errors.append("missing execution-service-netpol")
    else:
        req_internal = {
            ("postgres", 5432),
            ("redis", 6379),
            ("kafka", 9092),
            ("auth-service", 8081),
            ("orchestrator-service", 8082),
        }
        seen_internal: set[tuple[str, int]] = set()
        exec_public_ports: set[int] = set()
        for rule in (exec_pol.get("spec") or {}).get("egress") or []:
            tos = rule.get("to") or []
            ports = [(p.get("protocol"), p.get("port")) for p in (rule.get("ports") or [])]
            if not tos:
                errors.append(f"execution-service-netpol has unrestricted egress rule without 'to': {rule}")
            for t in tos:
                if "podSelector" in t:
                    tgt = ((t["podSelector"]).get("matchLabels") or {}).get("app.kubernetes.io/name")
                    for proto, port in ports:
                        if proto == "TCP":
                            seen_internal.add((tgt, port))
                elif "ipBlock" in t:
                    ipb = t["ipBlock"]
                    exc = set(ipb.get("except") or [])
                    missing = REQUIRED_EXCEPT_CIDRS - exc
                    if missing:
                        errors.append(f"execution-service-netpol ipBlock missing except CIDRs: {sorted(missing)}")
                    for proto, port in ports:
                        if proto == "TCP":
                            exec_public_ports.add(port)
        missing_int = req_internal - seen_internal
        if missing_int:
            errors.append(f"execution-service-netpol missing internal egress: {sorted(missing_int)}")
        if 80 in exec_public_ports:
            errors.append("execution-service-netpol must not permit plaintext TCP 80 egress in base staging/prod policy")
        if exec_public_ports != {443}:
            errors.append(f"execution-service-netpol public egress ports expected {{443}}, got {sorted(exec_public_ports)}")

    # 5. No unrestricted egress (missing 'to' or ipBlock missing metadata/RFC1918 except) on orchestrator/planning
    for pname in ("orchestrator-service-netpol", "planning-service-netpol"):
        pol = policies.get(pname)
        if not pol:
            errors.append(f"missing {pname}")
            continue
        for rule in (pol.get("spec") or {}).get("egress") or []:
            tos = rule.get("to") or []
            if not tos:
                errors.append(f"{pname} has unrestricted egress rule without 'to': {rule}")
            for t in tos:
                if "ipBlock" in t:
                    exc = set(t["ipBlock"].get("except") or [])
                    missing = REQUIRED_EXCEPT_CIDRS - exc
                    if missing:
                        errors.append(f"{pname} ipBlock missing except CIDRs: {sorted(missing)}")

    # 6. Verify execution-service ConfigMap carries explicit fail-closed HTTP governance defaults
    cfg_docs = [d for d in docs if d.get("kind") == "ConfigMap" and (d.get("metadata") or {}).get("name") == "execution-service-config"]
    if len(cfg_docs) != 1:
        errors.append(f"expected 1 execution-service-config ConfigMap, found {len(cfg_docs)}")
    else:
        data = cfg_docs[0].get("data") or {}
        for k, expected in {
            "ORYNX_EXECUTION_HTTP_ALLOWED_PORTS": "443",
            "ORYNX_EXECUTION_HTTP_FAIL_CLOSED_EMPTY_ALLOWLIST": "true",
            "ORYNX_EXECUTION_HTTP_GOVERNANCE_ENABLED": "true",
        }.items():
            if data.get(k) != expected:
                errors.append(f"execution-service-config {k}={data.get(k)!r}, expected {expected!r}")

    print(f"SCANNED_YAML_FILES={len(yaml_files)} WORKLOADS={len(workloads)} POLICIES={len(policies)} SERVICES={len(services)}")
    if errors:
        for e in errors:
            print(f"ERROR: {e}", file=sys.stderr)
        return 1
    print("NETWORK_POLICY_STATIC_VALIDATION=PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
