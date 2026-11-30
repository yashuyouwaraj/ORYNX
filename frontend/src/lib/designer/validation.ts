import type {
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  ValidationIssue,
  ValidationReport,
} from "./types.ts";

export const DAG_BOUNDS = {
  MAX_NODES: 100,
  MAX_EDGES: 500,
  MAX_DEPTH: 32,
  MIN_TIMEOUT_MS: 100,
  MAX_TIMEOUT_MS: 300_000,
  MAX_RETRIES: 10,
  MAX_RETRY_BACKOFF_MS: 60_000,
  MIN_RETRY_MULTIPLIER: 1.0,
  MAX_RETRY_MULTIPLIER: 10.0,
} as const;

const VALID_KEY_REGEX = /^[A-Za-z0-9._-]{1,64}$/;
const SECRET_SYNTAX_REGEX = /\{\{\s*secret:/i;
const ALLOWED_TYPES = new Set([
  "HTTP_CALL",
  "TRANSFORM",
  "ECHO",
  "SIMULATED",
  "NOOP",
]);
const ALLOWED_METHODS = new Set(["GET", "POST", "PUT", "PATCH", "DELETE"]);

export function tryParseJsonObject(
  raw: string | undefined,
): { ok: true; value?: Record<string, unknown> } | { ok: false; error: string } {
  if (!raw || raw.trim() === "") {
    return { ok: true, value: undefined };
  }
  try {
    const parsed: unknown = JSON.parse(raw);
    if (
      parsed === null ||
      typeof parsed !== "object" ||
      Array.isArray(parsed)
    ) {
      return { ok: false, error: "Must be a JSON object (e.g. {\"key\": \"value\"})." };
    }
    return { ok: true, value: parsed as Record<string, unknown> };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Invalid JSON syntax",
    };
  }
}

/**
 * Checks whether adding an edge (source -> target) would introduce a cycle.
 */
export function wouldCreateCycle(
  nodes: DesignerNode[],
  edges: DesignerEdge[],
  source: string,
  target: string,
): boolean {
  if (source === target) return true;

  const adj = new Map<string, string[]>();
  for (const n of nodes) adj.set(n.id, []);
  for (const e of edges) {
    adj.get(e.source)?.push(e.target);
  }
  adj.get(source)?.push(target);

  // Reachability from target to source implies a cycle
  const visited = new Set<string>();
  const stack = [target];
  while (stack.length > 0) {
    const cur = stack.pop()!;
    if (cur === source) return true;
    if (visited.has(cur)) continue;
    visited.add(cur);
    for (const next of adj.get(cur) ?? []) {
      if (!visited.has(next)) stack.push(next);
    }
  }
  return false;
}

/**
 * Deterministic structural and configuration validator aligned with backend DagValidator.
 */
export function validateDesignerDraft(draft: DesignerDraft): ValidationReport {
  const issues: ValidationIssue[] = [];

  if (!draft.name.trim()) {
    issues.push({
      id: "wf-name-missing",
      severity: "error",
      code: "WORKFLOW_NAME_REQUIRED",
      message: "Workflow name is required before creating a workflow.",
    });
  }

  if (!draft.goal.trim()) {
    issues.push({
      id: "wf-goal-missing",
      severity: "error",
      code: "WORKFLOW_GOAL_REQUIRED",
      message: "Workflow goal is required by the orchestrator contract.",
    });
  }

  if (draft.nodes.length === 0) {
    issues.push({
      id: "dag-empty",
      severity: "error",
      code: "EMPTY_DAG",
      message: "Workflow DAG must contain at least one task node.",
    });
    return finalizeReport(issues, 0);
  }

  if (draft.nodes.length > DAG_BOUNDS.MAX_NODES) {
    issues.push({
      id: "dag-max-nodes",
      severity: "error",
      code: "MAX_NODES_EXCEEDED",
      message: `DAG exceeds maximum of ${DAG_BOUNDS.MAX_NODES} nodes.`,
    });
  }

  if (draft.edges.length > DAG_BOUNDS.MAX_EDGES) {
    issues.push({
      id: "dag-max-edges",
      severity: "error",
      code: "MAX_EDGES_EXCEEDED",
      message: `DAG exceeds maximum of ${DAG_BOUNDS.MAX_EDGES} edges.`,
    });
  }

  const nodeById = new Map<string, DesignerNode>();
  const keyCounts = new Map<string, number>();

  for (const node of draft.nodes) {
    nodeById.set(node.id, node);
    const trimmedKey = node.taskKey.trim();
    keyCounts.set(trimmedKey, (keyCounts.get(trimmedKey) ?? 0) + 1);

    if (!node.name.trim()) {
      issues.push({
        id: `node-name-${node.id}`,
        severity: "error",
        code: "NODE_NAME_REQUIRED",
        message: `Task '${node.taskKey || node.id}' requires a non-blank name.`,
        nodeId: node.id,
      });
    }

    if (!VALID_KEY_REGEX.test(trimmedKey)) {
      issues.push({
        id: `node-key-invalid-${node.id}`,
        severity: "error",
        code: "INVALID_TASK_KEY",
        message: `Task key '${node.taskKey}' must match ^[A-Za-z0-9._-]{1,64}$.`,
        nodeId: node.id,
      });
    }

    if (!ALLOWED_TYPES.has(node.taskType)) {
      issues.push({
        id: `node-type-${node.id}`,
        severity: "error",
        code: "UNSUPPORTED_TASK_TYPE",
        message: `Unsupported task type '${node.taskType}'.`,
        nodeId: node.id,
      });
    }

    if (
      !Number.isFinite(node.timeoutMs) ||
      node.timeoutMs < DAG_BOUNDS.MIN_TIMEOUT_MS ||
      node.timeoutMs > DAG_BOUNDS.MAX_TIMEOUT_MS
    ) {
      issues.push({
        id: `node-timeout-${node.id}`,
        severity: "error",
        code: "INVALID_TIMEOUT",
        message: `Task '${node.taskKey}' timeoutMs must be between ${DAG_BOUNDS.MIN_TIMEOUT_MS} and ${DAG_BOUNDS.MAX_TIMEOUT_MS} ms.`,
        nodeId: node.id,
      });
    }

    if (
      !Number.isInteger(node.maxRetries) ||
      node.maxRetries < 0 ||
      node.maxRetries > DAG_BOUNDS.MAX_RETRIES
    ) {
      issues.push({
        id: `node-retries-${node.id}`,
        severity: "error",
        code: "INVALID_MAX_RETRIES",
        message: `Task '${node.taskKey}' maxRetries must be an integer between 0 and ${DAG_BOUNDS.MAX_RETRIES}.`,
        nodeId: node.id,
      });
    }

    const initBackoff = node.retryPolicy.initialBackoffMs;
    if (
      initBackoff !== undefined &&
      (!Number.isInteger(initBackoff) ||
        initBackoff < 0 ||
        initBackoff > DAG_BOUNDS.MAX_RETRY_BACKOFF_MS)
    ) {
      issues.push({
        id: `node-init-backoff-${node.id}`,
        severity: "error",
        code: "INVALID_RETRY_BACKOFF",
        message: `Task '${node.taskKey}' initialBackoffMs must be an integer between 0 and ${DAG_BOUNDS.MAX_RETRY_BACKOFF_MS}.`,
        nodeId: node.id,
      });
    }

    const maxBackoff = node.retryPolicy.maxBackoffMs;
    if (
      maxBackoff !== undefined &&
      (!Number.isInteger(maxBackoff) ||
        maxBackoff < 0 ||
        maxBackoff > DAG_BOUNDS.MAX_RETRY_BACKOFF_MS)
    ) {
      issues.push({
        id: `node-max-backoff-${node.id}`,
        severity: "error",
        code: "INVALID_RETRY_BACKOFF",
        message: `Task '${node.taskKey}' maxBackoffMs must be an integer between 0 and ${DAG_BOUNDS.MAX_RETRY_BACKOFF_MS}.`,
        nodeId: node.id,
      });
    }

    if (
      initBackoff !== undefined &&
      maxBackoff !== undefined &&
      maxBackoff < initBackoff
    ) {
      issues.push({
        id: `node-backoff-order-${node.id}`,
        severity: "error",
        code: "INVALID_RETRY_BACKOFF_ORDER",
        message: `Task '${node.taskKey}' maxBackoffMs (${maxBackoff}) must be >= initialBackoffMs (${initBackoff}).`,
        nodeId: node.id,
      });
    }

    const mult = node.retryPolicy.backoffMultiplier;
    if (
      mult !== undefined &&
      (!Number.isFinite(mult) ||
        mult < DAG_BOUNDS.MIN_RETRY_MULTIPLIER ||
        mult > DAG_BOUNDS.MAX_RETRY_MULTIPLIER)
    ) {
      issues.push({
        id: `node-backoff-mult-${node.id}`,
        severity: "error",
        code: "INVALID_RETRY_MULTIPLIER",
        message: `Task '${node.taskKey}' backoffMultiplier must be between ${DAG_BOUNDS.MIN_RETRY_MULTIPLIER} and ${DAG_BOUNDS.MAX_RETRY_MULTIPLIER}.`,
        nodeId: node.id,
      });
    }

    if (node.taskType === "HTTP_CALL") {
      const method = (node.config.method ?? "GET").toUpperCase();
      if (!ALLOWED_METHODS.has(method)) {
        issues.push({
          id: `node-http-method-${node.id}`,
          severity: "error",
          code: "INVALID_HTTP_METHOD",
          message: `HTTP_CALL '${node.taskKey}' has unsupported method '${method}'.`,
          nodeId: node.id,
        });
      }
      const url = node.config.url?.trim() ?? "";
      if (!url) {
        issues.push({
          id: `node-http-url-${node.id}`,
          severity: "error",
          code: "HTTP_URL_REQUIRED",
          message: `HTTP_CALL '${node.taskKey}' requires a target URL.`,
          nodeId: node.id,
        });
      } else {
        const sanitized = url.replace(/\{\{tasks\.[^}]+\}\}/g, "placeholder");
        try {
          const parsedUrl = new URL(sanitized);
          if (
            parsedUrl.protocol !== "http:" &&
            parsedUrl.protocol !== "https:"
          ) {
            issues.push({
              id: `node-http-url-fmt-${node.id}`,
              severity: "error",
              code: "INVALID_HTTP_URL",
              message: `HTTP_CALL '${node.taskKey}' URL must use http:// or https://.`,
              nodeId: node.id,
            });
          } else if (parsedUrl.username || parsedUrl.password) {
            issues.push({
              id: `node-http-url-creds-${node.id}`,
              severity: "error",
              code: "HTTP_URL_CREDENTIALS_FORBIDDEN",
              message: `HTTP_CALL '${node.taskKey}' URL must not embed credentials; use {{secret:NAME}} in headers.`,
              nodeId: node.id,
            });
          }
        } catch {
          issues.push({
            id: `node-http-url-fmt-${node.id}`,
            severity: "error",
            code: "INVALID_HTTP_URL",
            message: `HTTP_CALL '${node.taskKey}' has a malformed URL.`,
            nodeId: node.id,
          });
        }
      }

      const headersCheck = tryParseJsonObject(node.config.headersJson);
      if (!headersCheck.ok) {
        issues.push({
          id: `node-http-headers-${node.id}`,
          severity: "error",
          code: "INVALID_HTTP_HEADERS_JSON",
          message: `HTTP_CALL '${node.taskKey}' headers: ${headersCheck.error}`,
          nodeId: node.id,
        });
      }
    } else {
      const cfgCheck = tryParseJsonObject(node.config.rawConfigJson);
      if (!cfgCheck.ok) {
        issues.push({
          id: `node-config-${node.id}`,
          severity: "error",
          code: "INVALID_CONFIG_JSON",
          message: `Task '${node.taskKey}' config: ${cfgCheck.error}`,
          nodeId: node.id,
        });
      } else if (
        node.config.rawConfigJson &&
        SECRET_SYNTAX_REGEX.test(node.config.rawConfigJson)
      ) {
        issues.push({
          id: `node-config-secret-${node.id}`,
          severity: "error",
          code: "SECRET_RESTRICTED_TO_HTTP_CALL",
          message: `Task '${node.taskKey}' of type ${node.taskType} must not reference {{secret:...}}; only HTTP_CALL tasks may resolve secrets.`,
          nodeId: node.id,
        });
      }
    }

    const whenCheck = tryParseJsonObject(node.whenJson);
    if (!whenCheck.ok) {
      issues.push({
        id: `node-when-${node.id}`,
        severity: "error",
        code: "INVALID_WHEN_JSON",
        message: `Task '${node.taskKey}' condition (when): ${whenCheck.error}`,
        nodeId: node.id,
      });
    } else if (node.whenJson && SECRET_SYNTAX_REGEX.test(node.whenJson)) {
      issues.push({
        id: `node-when-secret-${node.id}`,
        severity: "error",
        code: "SECRET_FORBIDDEN_IN_WHEN",
        message: `Task '${node.taskKey}' 'when' condition must not reference {{secret:...}}.`,
        nodeId: node.id,
      });
    }
  }

  for (const node of draft.nodes) {
    const trimmedKey = node.taskKey.trim();
    if (trimmedKey && (keyCounts.get(trimmedKey) ?? 0) > 1) {
      issues.push({
        id: `node-dup-key-${node.id}`,
        severity: "error",
        code: "DUPLICATE_TASK_KEY",
        message: `Duplicate taskKey '${trimmedKey}'. Each node must have a unique key.`,
        nodeId: node.id,
      });
    }
  }

  // Edge validation + adjacency build
  const inDegree = new Map<string, number>();
  const outDegree = new Map<string, number>();
  const adj = new Map<string, string[]>();
  for (const node of draft.nodes) {
    inDegree.set(node.id, 0);
    outDegree.set(node.id, 0);
    adj.set(node.id, []);
  }

  const seenEdges = new Set<string>();
  for (const edge of draft.edges) {
    if (!nodeById.has(edge.source) || !nodeById.has(edge.target)) {
      issues.push({
        id: `edge-ref-${edge.id}`,
        severity: "error",
        code: "INVALID_EDGE_REFERENCE",
        message: `Edge '${edge.id}' references a missing source or target node.`,
        edgeId: edge.id,
      });
      continue;
    }
    if (edge.source === edge.target) {
      issues.push({
        id: `edge-self-${edge.id}`,
        severity: "error",
        code: "SELF_CONNECTION",
        message: `Task '${nodeById.get(edge.source)?.taskKey}' cannot depend on itself.`,
        edgeId: edge.id,
        nodeId: edge.source,
      });
      continue;
    }
    const pair = `${edge.source}->${edge.target}`;
    if (seenEdges.has(pair)) {
      issues.push({
        id: `edge-dup-${edge.id}`,
        severity: "warning",
        code: "DUPLICATE_EDGE",
        message: `Duplicate dependency between '${nodeById.get(edge.source)?.taskKey}' and '${nodeById.get(edge.target)?.taskKey}'.`,
        edgeId: edge.id,
      });
      continue;
    }
    seenEdges.add(pair);
    adj.get(edge.source)!.push(edge.target);
    inDegree.set(edge.target, (inDegree.get(edge.target) ?? 0) + 1);
    outDegree.set(edge.source, (outDegree.get(edge.source) ?? 0) + 1);
  }

  // Kahn's topological sort + depth calculation (1-indexed to match DagValidator)
  const queue: string[] = [];
  const depthMap = new Map<string, number>();
  for (const node of draft.nodes) {
    if ((inDegree.get(node.id) ?? 0) === 0) {
      queue.push(node.id);
      depthMap.set(node.id, 1);
    }
  }

  if (queue.length === 0 && draft.nodes.length > 0) {
    issues.push({
      id: "dag-no-root",
      severity: "error",
      code: "NO_ROOT_NODE",
      message: "DAG has no root (start) node with zero incoming dependencies.",
    });
  }

  let visitedCount = 0;
  let maxDepth = 0;
  while (queue.length > 0) {
    const cur = queue.shift()!;
    visitedCount++;
    const curDepth = depthMap.get(cur) ?? 1;
    if (curDepth > maxDepth) maxDepth = curDepth;

    for (const next of adj.get(cur) ?? []) {
      const nextDepth = Math.max(depthMap.get(next) ?? 1, curDepth + 1);
      depthMap.set(next, nextDepth);
      const nextIn = (inDegree.get(next) ?? 0) - 1;
      inDegree.set(next, nextIn);
      if (nextIn === 0) {
        queue.push(next);
      }
    }
  }

  if (visitedCount < draft.nodes.length) {
    issues.push({
      id: "dag-cycle",
      severity: "error",
      code: "CYCLE_DETECTED",
      message: "Cycle detected in workflow graph. Workflows must be acyclic (DAG).",
    });
  }

  if (maxDepth > DAG_BOUNDS.MAX_DEPTH) {
    issues.push({
      id: "dag-max-depth",
      severity: "error",
      code: "MAX_DEPTH_EXCEEDED",
      message: `DAG depth (${maxDepth}) exceeds backend limit of ${DAG_BOUNDS.MAX_DEPTH}.`,
    });
  }

  // Warn about disconnected / isolated nodes when graph has >1 node
  if (draft.nodes.length > 1) {
    for (const node of draft.nodes) {
      const hasIn = draft.edges.some((e) => e.target === node.id);
      const hasOut = (outDegree.get(node.id) ?? 0) > 0;
      if (!hasIn && !hasOut) {
        issues.push({
          id: `node-isolated-${node.id}`,
          severity: "warning",
          code: "DISCONNECTED_NODE",
          message: `Task '${node.taskKey}' is disconnected from the rest of the DAG.`,
          nodeId: node.id,
        });
      }
    }
  }

  return finalizeReport(issues, maxDepth);
}

function finalizeReport(
  issues: ValidationIssue[],
  maxDepth: number,
): ValidationReport {
  let errorCount = 0;
  let warningCount = 0;
  let infoCount = 0;
  for (const issue of issues) {
    if (issue.severity === "error") errorCount++;
    else if (issue.severity === "warning") warningCount++;
    else infoCount++;
  }
  return {
    valid: errorCount === 0,
    errorCount,
    warningCount,
    infoCount,
    maxDepth,
    issues,
  };
}
