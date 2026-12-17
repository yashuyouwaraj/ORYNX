import type { Capability } from "../../types/capability";
import type {
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  ValidationIssue,
  ValidationReport,
} from "./types.ts";

export interface DesignerValidationOptions {
  capabilities?: Capability[];
}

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
  MAX_CONFIG_BYTES: 16_384,
  MAX_TOTAL_WORKFLOW_CONFIG_BYTES: 262_144,
  MAX_CONFIG_NESTING_DEPTH: 8,
  MAX_CONFIG_KEYS: 64,
  MAX_CONDITION_DEPTH: 3,
  MAX_CONDITION_PREDICATES: 16,
  MAX_IN_LIST_SIZE: 128,
} as const;

const VALID_KEY_REGEX = /^[A-Za-z0-9._-]{1,64}$/;
const SECRET_SYNTAX_REGEX = /\{\{\s*secret:/i;
const SECRET_REF_REGEX = /^\{\{secret:([A-Za-z0-9._-]{1,64})\}\}$/;
const DATAFLOW_EXPR_REGEX =
  /^\{\{tasks\.([A-Za-z0-9._-]{1,64})\.output((?:\.[A-Za-z0-9_-]{1,64}|\[(?:0|[1-9][0-9]{0,3})\])+)\}\}$/;
const PATH_TOKEN_REGEX = /\.([A-Za-z0-9_-]{1,64})|\[(0|[1-9][0-9]{0,3})\]/g;
const ALLOWED_JOIN_POLICIES = new Set(["ALL_SUCCESS", "ANY_SUCCESS"]);
const ALLOWED_CONDITION_OPERATORS = new Set([
  "EQ",
  "NEQ",
  "GT",
  "GTE",
  "LT",
  "LTE",
  "CONTAINS",
  "IN",
  "EXISTS",
  "NOT_EXISTS",
]);
const ALLOWED_TYPES = new Set([
  "HTTP_CALL",
  "GOOGLE_CONNECTOR",
  "HUMAN_WAIT",
  "TRANSFORM",
  "ECHO",
  "SIMULATED",
  "NOOP",
  "IF_ELSE",
  "SWITCH",
  "MERGE",
  "LOOP",
  "WAIT",
  "CALL_WORKFLOW",
  "DATA_MAP",
  "CSV_PARSE",
  "HTML_EXTRACT",
]);
const ALLOWED_HUMAN_WAIT_TYPES = new Set(["APPROVAL", "SIGNAL"]);
const SIGNAL_TOKEN_REGEX = /^[A-Za-z0-9._-]{2,64}$/;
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
export function validateDesignerDraft(
  draft: DesignerDraft,
  options?: DesignerValidationOptions,
): ValidationReport {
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

    if (!ALLOWED_JOIN_POLICIES.has(node.joinPolicy)) {
      issues.push({
        id: `node-join-policy-${node.id}`,
        severity: "error",
        code: "UNSUPPORTED_JOIN_POLICY",
        message: `Task '${node.taskKey}' has unsupported joinPolicy '${node.joinPolicy}'.`,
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
  } else {
    // Compute transitive ancestors per taskKey and validate dataflow & secret expressions
    const ancestorsById = new Map<string, Set<string>>();
    for (const node of draft.nodes) {
      ancestorsById.set(node.id, new Set<string>());
    }
    const topoIn = new Map<string, number>();
    for (const node of draft.nodes) {
      topoIn.set(node.id, 0);
    }
    for (const pair of seenEdges) {
      const targetId = pair.split("->")[1]!;
      topoIn.set(targetId, (topoIn.get(targetId) ?? 0) + 1);
    }
    const ancQueue: string[] = [];
    for (const node of draft.nodes) {
      if ((topoIn.get(node.id) ?? 0) === 0) ancQueue.push(node.id);
    }
    while (ancQueue.length > 0) {
      const curId = ancQueue.shift()!;
      const curKey = nodeById.get(curId)?.taskKey.trim();
      const curAnc = ancestorsById.get(curId) ?? new Set<string>();
      for (const nextId of adj.get(curId) ?? []) {
        const nextAnc = ancestorsById.get(nextId)!;
        if (curKey) nextAnc.add(curKey);
        for (const a of curAnc) nextAnc.add(a);
        const rem = (topoIn.get(nextId) ?? 0) - 1;
        topoIn.set(nextId, rem);
        if (rem === 0) ancQueue.push(nextId);
      }
    }

    for (const node of draft.nodes) {
      const taskKey = node.taskKey.trim();
      const allowedAncestors = ancestorsById.get(node.id) ?? new Set<string>();
      const valuesToScan: unknown[] = [];

      if (node.taskType === "HTTP_CALL") {
        if (node.config.url) {
          if (SECRET_SYNTAX_REGEX.test(node.config.url)) {
            issues.push({
              id: `node-url-secret-${node.id}`,
              severity: "error",
              code: "SECRET_FORBIDDEN_IN_URL",
              message: `HTTP_CALL '${taskKey}' URL must not reference {{secret:...}}; place secrets in headers or body.`,
              nodeId: node.id,
            });
          }
          valuesToScan.push(node.config.url);
        }
        const headersParsed = tryParseJsonObject(node.config.headersJson);
        if (headersParsed.ok && headersParsed.value) {
          valuesToScan.push(headersParsed.value);
        }
        if (node.config.bodyText) {
          valuesToScan.push(node.config.bodyText);
        }
      } else if (node.taskType === "HUMAN_WAIT") {
        const waitType = (node.config.waitType ?? "APPROVAL").toUpperCase();
        if (!ALLOWED_HUMAN_WAIT_TYPES.has(waitType)) {
          issues.push({
            id: `node-hw-type-${node.id}`,
            severity: "error",
            code: "HUMAN_WAIT_INVALID_TYPE",
            message: `HUMAN_WAIT '${taskKey}' waitType must be APPROVAL or SIGNAL.`,
            nodeId: node.id,
          });
        }
        const prompt = (node.config.prompt ?? "").trim();
        if (!prompt) {
          issues.push({
            id: `node-hw-prompt-${node.id}`,
            severity: "error",
            code: "HUMAN_WAIT_PROMPT_REQUIRED",
            message: `HUMAN_WAIT '${taskKey}' requires a non-blank prompt.`,
            nodeId: node.id,
          });
        } else if (prompt.length > 1000) {
          issues.push({
            id: `node-hw-prompt-len-${node.id}`,
            severity: "error",
            code: "HUMAN_WAIT_PROMPT_TOO_LONG",
            message: `HUMAN_WAIT '${taskKey}' prompt must not exceed 1000 characters.`,
            nodeId: node.id,
          });
        }
        const sig = (node.config.expectedSignalName ?? "").trim();
        if (waitType === "SIGNAL") {
          if (!sig) {
            issues.push({
              id: `node-hw-signal-req-${node.id}`,
              severity: "error",
              code: "HUMAN_WAIT_SIGNAL_REQUIRED",
              message: `HUMAN_WAIT '${taskKey}' requires expectedSignalName when waitType is SIGNAL.`,
              nodeId: node.id,
            });
          } else if (!SIGNAL_TOKEN_REGEX.test(sig)) {
            issues.push({
              id: `node-hw-signal-fmt-${node.id}`,
              severity: "error",
              code: "HUMAN_WAIT_SIGNAL_INVALID",
              message: `HUMAN_WAIT '${taskKey}' expectedSignalName must match ^[A-Za-z0-9._-]{2,64}$.`,
              nodeId: node.id,
            });
          }
        } else if (sig) {
          issues.push({
            id: `node-hw-signal-forbid-${node.id}`,
            severity: "error",
            code: "HUMAN_WAIT_SIGNAL_FORBIDDEN",
            message: `HUMAN_WAIT '${taskKey}' expectedSignalName is only allowed when waitType is SIGNAL.`,
            nodeId: node.id,
          });
        }
        const rawTimeout = (node.config.timeoutSeconds ?? "").trim();
        if (rawTimeout) {
          const sec = Number(rawTimeout);
          if (!Number.isInteger(sec) || sec < 10 || sec > 2_592_000) {
            issues.push({
              id: `node-hw-timeout-${node.id}`,
              severity: "error",
              code: "HUMAN_WAIT_TIMEOUT_INVALID",
              message: `HUMAN_WAIT '${taskKey}' timeoutSeconds must be an integer between 10 and 2592000.`,
              nodeId: node.id,
            });
          }
        }
        if (prompt) {
          if (SECRET_SYNTAX_REGEX.test(prompt)) {
            issues.push({
              id: `node-hw-secret-prompt-${node.id}`,
              severity: "error",
              code: "SECRET_RESTRICTED_TO_HTTP_CALL",
              message: `HUMAN_WAIT '${taskKey}' prompt must not reference {{secret:...}}; only HTTP_CALL tasks may resolve secrets.`,
              nodeId: node.id,
            });
          }
          valuesToScan.push(prompt);
        }
        if (sig) {
          if (SECRET_SYNTAX_REGEX.test(sig)) {
            issues.push({
              id: `node-hw-secret-sig-${node.id}`,
              severity: "error",
              code: "SECRET_RESTRICTED_TO_HTTP_CALL",
              message: `HUMAN_WAIT '${taskKey}' expectedSignalName must not reference {{secret:...}}.`,
              nodeId: node.id,
            });
          }
          valuesToScan.push(sig);
        }
      } else {
        const cfgParsed = tryParseJsonObject(node.config.rawConfigJson);
        if (cfgParsed.ok && cfgParsed.value) {
          valuesToScan.push(cfgParsed.value);
        }
      }

      const whenParsed = tryParseJsonObject(node.whenJson);
      if (whenParsed.ok && whenParsed.value) {
        valuesToScan.push(whenParsed.value);
        validateWhenConditionObject(
          node.id,
          taskKey,
          whenParsed.value,
          1,
          { value: 0 },
          issues,
        );
      }

      const exprCount = { value: 0 };
      for (const val of valuesToScan) {
        validateExpressionsInValue(
          node.id,
          taskKey,
          val,
          allowedAncestors,
          node.taskType === "HTTP_CALL",
          exprCount,
          issues,
        );
      }
    }

    // Validate per-task and total config payload bounds (aligned with DagValidator)
    let totalConfigBytes = 0;
    for (const node of draft.nodes) {
      const taskKey = node.taskKey.trim();
      let configObj: Record<string, unknown> | undefined;
      if (node.taskType === "HTTP_CALL") {
        const httpCfg: Record<string, unknown> = {
          method: node.config.method ?? "GET",
          url: node.config.url?.trim() ?? "",
        };
        const headersParsed = tryParseJsonObject(node.config.headersJson);
        if (headersParsed.ok && headersParsed.value) {
          httpCfg.headers = headersParsed.value;
        }
        if (node.config.bodyText && node.config.bodyText.trim() !== "") {
          httpCfg.body = node.config.bodyText;
        }
        configObj = httpCfg;
      } else {
        const cfgParsed = tryParseJsonObject(node.config.rawConfigJson);
        if (cfgParsed.ok && cfgParsed.value) {
          configObj = cfgParsed.value;
        }
      }
      if (configObj) {
        totalConfigBytes += validateConfigPayloadBounds(
          node.id,
          taskKey,
          configObj,
          issues,
        );
      }
    }
    if (totalConfigBytes > DAG_BOUNDS.MAX_TOTAL_WORKFLOW_CONFIG_BYTES) {
      issues.push({
        id: "dag-total-config-bytes",
        severity: "error",
        code: "TOTAL_CONFIG_BYTES_EXCEEDED",
        message: `Workflow DAG total config payload exceeds maximum limit of ${DAG_BOUNDS.MAX_TOTAL_WORKFLOW_CONFIG_BYTES} bytes.`,
      });
    }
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

  if (options?.capabilities) {
    validateCapabilityReferences(draft.nodes, options.capabilities, issues);
  }

  return finalizeReport(issues, maxDepth);
}

function validateCapabilityReferences(
  nodes: DesignerNode[],
  capabilities: Capability[],
  issues: ValidationIssue[],
): void {
  for (const node of nodes) {
    const rawKey = node.config.capabilityKey?.trim();
    if (!rawKey) continue;
    const normalizedKey = rawKey.toLowerCase();
    const rawVersion = node.config.capabilityVersion?.trim();
    const taskKey = node.taskKey.trim() || node.id;

    const matches = capabilities.filter(
      (c) => c.capabilityKey.toLowerCase() === normalizedKey,
    );
    const matched = rawVersion
      ? matches.find((c) => c.version === rawVersion)
      : (matches.find((c) => c.status === "ACTIVE") ?? matches[0]);

    if (!matched) {
      issues.push({
        id: `node-cap-unknown-${node.id}`,
        severity: "warning",
        code: "UNKNOWN_CAPABILITY",
        message: `Task '${taskKey}' references capability '${rawKey}${rawVersion ? `@${rawVersion}` : ""}', which was not found in the Capability Registry.`,
        nodeId: node.id,
      });
      continue;
    }

    if (matched.status === "DEPRECATED") {
      issues.push({
        id: `node-cap-deprecated-${node.id}`,
        severity: "warning",
        code: "DEPRECATED_CAPABILITY",
        message: `Task '${taskKey}' references deprecated capability '${matched.capabilityKey}@${matched.version}'${matched.deprecatedReason ? `: ${matched.deprecatedReason}` : "."}`,
        nodeId: node.id,
      });
    }

    if (
      matched.executionType &&
      matched.executionType.toUpperCase() !== node.taskType
    ) {
      issues.push({
        id: `node-cap-incompatible-${node.id}`,
        severity: "error",
        code: "INCOMPATIBLE_CAPABILITY_TYPE",
        message: `Task '${taskKey}' references capability '${matched.capabilityKey}' (executionType=${matched.executionType}), which is incompatible with taskType '${node.taskType}'.`,
        nodeId: node.id,
      });
    }
  }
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

function validateExpressionsInValue(
  nodeId: string,
  taskKey: string,
  value: unknown,
  allowedAncestors: Set<string>,
  allowSecrets: boolean,
  exprCount: { value: number },
  issues: ValidationIssue[],
): void {
  if (typeof value === "string") {
    validateExpressionsInString(
      nodeId,
      taskKey,
      value,
      allowedAncestors,
      allowSecrets,
      exprCount,
      issues,
    );
  } else if (Array.isArray(value)) {
    for (const item of value) {
      validateExpressionsInValue(
        nodeId,
        taskKey,
        item,
        allowedAncestors,
        allowSecrets,
        exprCount,
        issues,
      );
    }
  } else if (value !== null && typeof value === "object") {
    for (const v of Object.values(value)) {
      validateExpressionsInValue(
        nodeId,
        taskKey,
        v,
        allowedAncestors,
        allowSecrets,
        exprCount,
        issues,
      );
    }
  }
}

function validateExpressionsInString(
  nodeId: string,
  taskKey: string,
  text: string,
  allowedAncestors: Set<string>,
  allowSecrets: boolean,
  exprCount: { value: number },
  issues: ValidationIssue[],
): void {
  if (!text.includes("{{")) return;
  let idx = 0;
  while (idx < text.length) {
    const open = text.indexOf("{{", idx);
    if (open < 0) return;
    if (open > 0 && text.charAt(open - 1) === "\\") {
      idx = open + 2;
      continue;
    }
    const close = text.indexOf("}}", open + 2);
    if (close < 0) {
      if (text.startsWith("{{tasks", open)) {
        issues.push({
          id: `node-expr-unclosed-${nodeId}-${open}`,
          severity: "error",
          code: "UNCLOSED_DATAFLOW_EXPRESSION",
          message: `Task '${taskKey}' contains an unclosed dataflow expression.`,
          nodeId,
        });
      } else if (text.startsWith("{{secret:", open)) {
        issues.push({
          id: `node-secret-unclosed-${nodeId}-${open}`,
          severity: "error",
          code: "UNCLOSED_SECRET_PLACEHOLDER",
          message: `Task '${taskKey}' contains an unclosed secret placeholder.`,
          nodeId,
        });
      }
      idx = open + 2;
      continue;
    }

    const token = text.slice(open, close + 2);
    if (token.startsWith("{{secret:")) {
      if (allowSecrets && !SECRET_REF_REGEX.test(token)) {
        issues.push({
          id: `node-secret-malformed-${nodeId}-${open}`,
          severity: "error",
          code: "MALFORMED_SECRET_PLACEHOLDER",
          message: `Task '${taskKey}' contains a malformed secret placeholder.`,
          nodeId,
        });
      }
      idx = close + 2;
      continue;
    }

    if (token.startsWith("{{tasks")) {
      exprCount.value++;
      if (exprCount.value > 64) {
        issues.push({
          id: `node-expr-count-${nodeId}`,
          severity: "error",
          code: "DATAFLOW_EXPRESSION_LIMIT",
          message: `Task '${taskKey}' exceeds maximum dataflow expression limit of 64.`,
          nodeId,
        });
      } else if (token.length > 256) {
        issues.push({
          id: `node-expr-len-${nodeId}-${open}`,
          severity: "error",
          code: "DATAFLOW_EXPRESSION_TOO_LONG",
          message: `Task '${taskKey}' dataflow expression exceeds maximum length of 256.`,
          nodeId,
        });
      } else {
        const match = DATAFLOW_EXPR_REGEX.exec(token);
        if (!match) {
          issues.push({
            id: `node-expr-malformed-${nodeId}-${open}`,
            severity: "error",
            code: "MALFORMED_DATAFLOW_EXPRESSION",
            message: `Task '${taskKey}' has malformed dataflow expression '${token}'. Expected {{tasks.<key>.output.<field>}}.`,
            nodeId,
          });
        } else {
          const refKey = match[1]!;
          const pathPart = match[2]!;
          if (refKey === taskKey) {
            issues.push({
              id: `node-expr-self-${nodeId}-${open}`,
              severity: "error",
              code: "SELF_DATAFLOW_REFERENCE",
              message: `Task '${taskKey}' cannot reference its own output in dataflow expression.`,
              nodeId,
            });
          } else if (!allowedAncestors.has(refKey)) {
            issues.push({
              id: `node-expr-anc-${nodeId}-${open}`,
              severity: "error",
              code: "NON_ANCESTOR_DATAFLOW_REFERENCE",
              message: `Task '${taskKey}' references non-ancestor task '${refKey}' in dataflow expression.`,
              nodeId,
            });
          }
          PATH_TOKEN_REGEX.lastIndex = 0;
          let segments = 0;
          while (PATH_TOKEN_REGEX.exec(pathPart) !== null) {
            segments++;
            if (segments > 8) {
              issues.push({
                id: `node-expr-depth-${nodeId}-${open}`,
                severity: "error",
                code: "DATAFLOW_PATH_TOO_DEEP",
                message: `Task '${taskKey}' dataflow path exceeds maximum depth of 8.`,
                nodeId,
              });
              break;
            }
          }
        }
      }
    } else {
      issues.push({
        id: `node-expr-unsupported-${nodeId}-${open}`,
        severity: "error",
        code: "UNSUPPORTED_EXPRESSION_SYNTAX",
        message: `Task '${taskKey}' contains unsupported expression syntax '${token}'.`,
        nodeId,
      });
    }

    idx = close + 2;
  }
}

function validateWhenConditionObject(
  nodeId: string,
  taskKey: string,
  cond: Record<string, unknown>,
  depth: number,
  predicateCount: { value: number },
  issues: ValidationIssue[],
): void {
  if (depth > DAG_BOUNDS.MAX_CONDITION_DEPTH) {
    issues.push({
      id: `node-when-depth-${nodeId}-${depth}`,
      severity: "error",
      code: "WHEN_DEPTH_EXCEEDED",
      message: `Task '${taskKey}' 'when' condition exceeds maximum nesting depth of ${DAG_BOUNDS.MAX_CONDITION_DEPTH}.`,
      nodeId,
    });
    return;
  }

  const hasAll = Object.prototype.hasOwnProperty.call(cond, "all");
  const hasAny = Object.prototype.hasOwnProperty.call(cond, "any");
  const hasOp = Object.prototype.hasOwnProperty.call(cond, "operator");
  const forms = (hasAll ? 1 : 0) + (hasAny ? 1 : 0) + (hasOp ? 1 : 0);

  if (forms !== 1) {
    issues.push({
      id: `node-when-form-${nodeId}-${depth}`,
      severity: "error",
      code: "INVALID_WHEN_FORM",
      message: `Task '${taskKey}' 'when' condition must specify exactly one of 'all', 'any', or leaf 'operator'.`,
      nodeId,
    });
    return;
  }

  if (hasAll || hasAny) {
    const rawList = hasAll ? cond.all : cond.any;
    if (!Array.isArray(rawList) || rawList.length === 0) {
      issues.push({
        id: `node-when-list-${nodeId}-${depth}`,
        severity: "error",
        code: "INVALID_WHEN_COMBINATOR",
        message: `Task '${taskKey}' 'when' combinator must contain a non-empty array of conditions.`,
        nodeId,
      });
      return;
    }
    for (const child of rawList) {
      if (child === null || typeof child !== "object" || Array.isArray(child)) {
        issues.push({
          id: `node-when-child-${nodeId}-${depth}`,
          severity: "error",
          code: "INVALID_WHEN_CHILD",
          message: `Task '${taskKey}' 'when' combinator entry must be a condition object.`,
          nodeId,
        });
        return;
      }
      validateWhenConditionObject(
        nodeId,
        taskKey,
        child as Record<string, unknown>,
        depth + 1,
        predicateCount,
        issues,
      );
    }
    return;
  }

  predicateCount.value++;
  if (predicateCount.value > DAG_BOUNDS.MAX_CONDITION_PREDICATES) {
    issues.push({
      id: `node-when-pred-limit-${nodeId}`,
      severity: "error",
      code: "WHEN_PREDICATE_LIMIT",
      message: `Task '${taskKey}' 'when' condition exceeds maximum predicate count of ${DAG_BOUNDS.MAX_CONDITION_PREDICATES}.`,
      nodeId,
    });
    return;
  }

  const rawOp = cond.operator;
  if (typeof rawOp !== "string" || !rawOp.trim()) {
    issues.push({
      id: `node-when-op-missing-${nodeId}`,
      severity: "error",
      code: "WHEN_OPERATOR_REQUIRED",
      message: `Task '${taskKey}' 'when' predicate requires a non-blank 'operator'.`,
      nodeId,
    });
    return;
  }
  const op = rawOp.trim().toUpperCase();
  if (!ALLOWED_CONDITION_OPERATORS.has(op)) {
    issues.push({
      id: `node-when-op-invalid-${nodeId}`,
      severity: "error",
      code: "UNSUPPORTED_WHEN_OPERATOR",
      message: `Task '${taskKey}' 'when' has unsupported operator '${rawOp}'.`,
      nodeId,
    });
    return;
  }

  if (!Object.prototype.hasOwnProperty.call(cond, "left")) {
    issues.push({
      id: `node-when-left-${nodeId}`,
      severity: "error",
      code: "WHEN_LEFT_REQUIRED",
      message: `Task '${taskKey}' 'when' predicate requires 'left' operand.`,
      nodeId,
    });
  }

  const unary = op === "EXISTS" || op === "NOT_EXISTS";
  const hasRight = Object.prototype.hasOwnProperty.call(cond, "right");
  if (unary && hasRight) {
    issues.push({
      id: `node-when-unary-right-${nodeId}`,
      severity: "error",
      code: "WHEN_UNARY_FORBIDS_RIGHT",
      message: `Task '${taskKey}' 'when' unary operator '${op}' must not specify 'right'.`,
      nodeId,
    });
  } else if (!unary && !hasRight) {
    issues.push({
      id: `node-when-right-${nodeId}`,
      severity: "error",
      code: "WHEN_RIGHT_REQUIRED",
      message: `Task '${taskKey}' 'when' operator '${op}' requires 'right' operand.`,
      nodeId,
    });
  }

  if (
    op === "IN" &&
    Array.isArray(cond.right) &&
    cond.right.length > DAG_BOUNDS.MAX_IN_LIST_SIZE
  ) {
    issues.push({
      id: `node-when-in-limit-${nodeId}`,
      severity: "error",
      code: "WHEN_IN_LIST_TOO_LARGE",
      message: `Task '${taskKey}' 'when' IN list exceeds maximum size of ${DAG_BOUNDS.MAX_IN_LIST_SIZE}.`,
      nodeId,
    });
  }
}

function validateConfigPayloadBounds(
  nodeId: string,
  taskKey: string,
  config: Record<string, unknown>,
  issues: ValidationIssue[],
): number {
  if (Object.keys(config).length > DAG_BOUNDS.MAX_CONFIG_KEYS) {
    issues.push({
      id: `node-config-keys-${nodeId}`,
      severity: "error",
      code: "CONFIG_KEYS_EXCEEDED",
      message: `Task '${taskKey}' config exceeds maximum top-level key limit of ${DAG_BOUNDS.MAX_CONFIG_KEYS}.`,
      nodeId,
    });
  }

  const checkDepth = (val: unknown, depth: number): boolean => {
    if (depth > DAG_BOUNDS.MAX_CONFIG_NESTING_DEPTH) {
      return false;
    }
    if (Array.isArray(val)) {
      return val.every((item) => checkDepth(item, depth + 1));
    }
    if (val !== null && typeof val === "object") {
      return Object.values(val).every((v) => checkDepth(v, depth + 1));
    }
    return true;
  };

  if (!checkDepth(config, 1)) {
    issues.push({
      id: `node-config-depth-${nodeId}`,
      severity: "error",
      code: "CONFIG_DEPTH_EXCEEDED",
      message: `Task '${taskKey}' config exceeds maximum nesting depth of ${DAG_BOUNDS.MAX_CONFIG_NESTING_DEPTH}.`,
      nodeId,
    });
  }

  try {
    const serialized = JSON.stringify(config);
    const bytes = new TextEncoder().encode(serialized).length;
    if (bytes > DAG_BOUNDS.MAX_CONFIG_BYTES) {
      issues.push({
        id: `node-config-bytes-${nodeId}`,
        severity: "error",
        code: "CONFIG_BYTES_EXCEEDED",
        message: `Task '${taskKey}' config exceeds maximum serialized size of ${DAG_BOUNDS.MAX_CONFIG_BYTES} bytes.`,
        nodeId,
      });
    }
    return bytes;
  } catch {
    return 0;
  }
}
