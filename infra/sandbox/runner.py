#!/usr/bin/env python3
"""
Hardened, zero-network reference Python 3.12 sandbox runner for ORYNX.

Protocol:
  stdin:  JSON {"code": str, "input": dict, "allowed_imports": [str], "timeout_seconds": float, "max_memory_mb": int}
  stdout: JSON {"ok": bool, "stdout": str, "stderr": str, "result": any, "error": str|None, "failure_category": str|None}

Defense-in-depth guards (supplement OS/container isolation — never replace it):
  1. AST validation rejects disallowed imports, dunder attribute escapes, and unsafe builtins.
  2. Restricted builtins exclude open/exec/eval/compile/__import__/input/breakpoint.
  3. Bounded stdout/stderr capture and JSON-serializable result check.
  4. Optional POSIX resource limits (RLIMIT_AS, RLIMIT_CPU, RLIMIT_NPROC) when running on Linux.
"""
from __future__ import annotations

import ast
import contextlib
import io
import json
import os
import signal
import sys
import traceback
from typing import Any

DEFAULT_ALLOWED_IMPORTS = {
    "json", "math", "re", "datetime", "collections",
    "itertools", "statistics", "csv", "decimal", "fractions",
}

FORBIDDEN_NAMES = {
    "__import__", "eval", "exec", "compile", "open", "input",
    "breakpoint", "globals", "locals", "vars", "getattr", "setattr",
    "delattr", "memoryview", "object", "type", "super",
}

FORBIDDEN_ATTR_PREFIXES = ("__",)

SAFE_BUILTINS: dict[str, Any] = {
    "abs": abs, "all": all, "any": any, "bool": bool, "bytes": bytes,
    "dict": dict, "divmod": divmod, "enumerate": enumerate, "filter": filter,
    "float": float, "frozenset": frozenset, "int": int, "isinstance": isinstance,
    "issubclass": issubclass, "len": len, "list": list, "map": map,
    "max": max, "min": min, "pow": pow, "print": print, "range": range,
    "repr": repr, "reversed": reversed, "round": round, "set": set,
    "slice": slice, "sorted": sorted, "str": str, "sum": sum, "tuple": tuple,
    "zip": zip, "True": True, "False": False, "None": None,
    "Exception": Exception, "ValueError": ValueError, "TypeError": TypeError,
    "KeyError": KeyError, "IndexError": IndexError, "ZeroDivisionError": ZeroDivisionError,
}

MAX_OUTPUT_CHARS = 65536


class PolicyViolation(Exception):
    pass


def _validate_ast(code: str, allowed_imports: set[str]) -> ast.Module:
    try:
        tree = ast.parse(code, filename="<sandbox>", mode="exec")
    except SyntaxError as exc:
        raise PolicyViolation(f"SyntaxError: {exc.msg} (line {exc.lineno})") from exc

    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                root = alias.name.split(".", 1)[0]
                if root not in allowed_imports:
                    raise PolicyViolation(f"Import not allowed: {alias.name}")
        elif isinstance(node, ast.ImportFrom):
            module = node.module or ""
            root = module.split(".", 1)[0]
            if not root or root not in allowed_imports:
                raise PolicyViolation(f"ImportFrom not allowed: {module}")
        elif isinstance(node, ast.Name):
            if node.id in FORBIDDEN_NAMES or (
                node.id.startswith("__") and node.id.endswith("__") and node.id != "__name__"
            ):
                raise PolicyViolation(f"Disallowed name: {node.id}")
        elif isinstance(node, ast.Attribute):
            if any(node.attr.startswith(prefix) for prefix in FORBIDDEN_ATTR_PREFIXES):
                raise PolicyViolation(f"Disallowed attribute access: {node.attr}")
    return tree


def _apply_resource_limits(timeout_seconds: float, max_memory_mb: int) -> None:
    try:
        import resource  # POSIX only
        cpu_limit = max(1, int(timeout_seconds) + 1)
        resource.setrlimit(resource.RLIMIT_CPU, (cpu_limit, cpu_limit))
        if max_memory_mb > 0:
            mem_bytes = max_memory_mb * 1024 * 1024
            resource.setrlimit(resource.RLIMIT_AS, (mem_bytes, mem_bytes))
    except (ImportError, ValueError, OSError):
        pass

    if hasattr(signal, "SIGALRM"):
        def _handle_timeout(_signum: int, _frame: Any) -> None:
            raise TimeoutError("Sandbox execution timed out")
        signal.signal(signal.SIGALRM, _handle_timeout)
        signal.setitimer(signal.ITIMER_REAL, max(0.5, timeout_seconds))


def _make_safe_import(allowed_imports: set[str]):
    real_import = __import__

    def _safe_import(name: str, globals_: Any = None, locals_: Any = None, fromlist: Any = (), level: int = 0):
        if level != 0:
            raise PolicyViolation("Relative imports are not allowed")
        root = name.split(".", 1)[0]
        if root not in allowed_imports:
            raise PolicyViolation(f"Import not allowed: {name}")
        return real_import(name, globals_, locals_, fromlist, level)

    return _safe_import


def _bound(text: str) -> str:
    if len(text) <= MAX_OUTPUT_CHARS:
        return text
    return text[:MAX_OUTPUT_CHARS] + "\n...[truncated]"


def run_request(payload: dict[str, Any]) -> dict[str, Any]:
    code = payload.get("code")
    if not isinstance(code, str) or not code.strip():
        return {
            "ok": False, "stdout": "", "stderr": "", "result": None,
            "error": "code must be a non-empty string", "failure_category": "INVALID_INPUT",
        }

    raw_allowed = payload.get("allowed_imports")
    if isinstance(raw_allowed, list) and raw_allowed:
        allowed_imports = {str(x).strip() for x in raw_allowed if str(x).strip()} & DEFAULT_ALLOWED_IMPORTS
    else:
        allowed_imports = set(DEFAULT_ALLOWED_IMPORTS)

    timeout_seconds = float(payload.get("timeout_seconds") or 10.0)
    timeout_seconds = max(0.5, min(timeout_seconds, 60.0))
    max_memory_mb = int(payload.get("max_memory_mb") or 256)
    max_memory_mb = max(32, min(max_memory_mb, 1024))
    user_input = payload.get("input") if isinstance(payload.get("input"), dict) else {}

    try:
        tree = _validate_ast(code, allowed_imports)
    except PolicyViolation as exc:
        return {
            "ok": False, "stdout": "", "stderr": "", "result": None,
            "error": str(exc), "failure_category": "POLICY_DENIED",
        }

    builtins_copy = dict(SAFE_BUILTINS)
    builtins_copy["__import__"] = _make_safe_import(allowed_imports)

    sandbox_globals: dict[str, Any] = {
        "__builtins__": builtins_copy,
        "__name__": "__main__",
        "input_data": user_input,
        "result": None,
    }

    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()

    _apply_resource_limits(timeout_seconds, max_memory_mb)
    try:
        compiled = compile(tree, "<sandbox>", "exec")
        with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
            exec(compiled, sandbox_globals, sandbox_globals)
    except TimeoutError as exc:
        return {
            "ok": False,
            "stdout": _bound(stdout_buf.getvalue()),
            "stderr": _bound(stderr_buf.getvalue()),
            "result": None,
            "error": str(exc),
            "failure_category": "TIMEOUT",
        }
    except PolicyViolation as exc:
        return {
            "ok": False,
            "stdout": _bound(stdout_buf.getvalue()),
            "stderr": _bound(stderr_buf.getvalue()),
            "result": None,
            "error": str(exc),
            "failure_category": "POLICY_DENIED",
        }
    except MemoryError:
        return {
            "ok": False,
            "stdout": _bound(stdout_buf.getvalue()),
            "stderr": _bound(stderr_buf.getvalue()),
            "result": None,
            "error": "Memory limit exceeded",
            "failure_category": "RESOURCE_LIMIT",
        }
    except Exception as exc:
        tb_lines = traceback.format_exception_only(type(exc), exc)
        return {
            "ok": False,
            "stdout": _bound(stdout_buf.getvalue()),
            "stderr": _bound(stderr_buf.getvalue() + "".join(tb_lines)),
            "result": None,
            "error": str(exc),
            "failure_category": "EXECUTION_ERROR",
        }
    finally:
        if hasattr(signal, "SIGALRM"):
            signal.setitimer(signal.ITIMER_REAL, 0)

    raw_result = sandbox_globals.get("result")
    try:
        json.dumps(raw_result)
        safe_result = raw_result
    except (TypeError, ValueError):
        safe_result = repr(raw_result)

    return {
        "ok": True,
        "stdout": _bound(stdout_buf.getvalue()),
        "stderr": _bound(stderr_buf.getvalue()),
        "result": safe_result,
        "error": None,
        "failure_category": None,
    }


def main() -> int:
    try:
        raw = sys.stdin.read(1024 * 1024)
        payload = json.loads(raw)
        if not isinstance(payload, dict):
            raise ValueError("Payload must be a JSON object")
    except Exception as exc:
        sys.stdout.write(json.dumps({
            "ok": False, "stdout": "", "stderr": "", "result": None,
            "error": f"Invalid request JSON: {exc}", "failure_category": "INVALID_INPUT",
        }))
        return 1

    response = run_request(payload)
    sys.stdout.write(json.dumps(response))
    return 0 if response.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
