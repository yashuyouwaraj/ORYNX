import type {
  DesignerDraft,
  DesignerNode,
  DesignerTaskType,
  HttpMethod,
} from "@/lib/designer/types";
import { tryParseJsonObject } from "@/lib/designer/validation";
import {
  sanitizeDisplayText,
  sanitizeJsonPayload,
} from "@/utils/workflowDetailHelpers";

export interface OutputFieldHint {
  field: string;
  description: string;
}

export interface UpstreamOutputSuggestion {
  taskKey: string;
  taskName: string;
  taskType: DesignerTaskType;
  fields: OutputFieldHint[];
}

export interface TaskFailureDiagnosis {
  category:
    | "SSRF_POLICY"
    | "SECRET_ERROR"
    | "DATAFLOW_ERROR"
    | "TIMEOUT"
    | "NETWORK_HTTP"
    | "CONFIGURATION"
    | "EXECUTION";
  label: string;
  guidance: string;
  actionLabel?: string;
  actionHref?: string;
}

export const SUPPORTED_TRANSFORM_OPERATIONS = [
  "UPPERCASE",
  "LOWERCASE",
  "CONCAT",
  "PICK_KEYS",
  "MERGE_UPSTREAM",
  "JSON_EXTRACT",
] as const;

export function getTaskOutputSchemaFields(
  taskType: DesignerTaskType,
): OutputFieldHint[] {
  switch (taskType) {
    case "HTTP_CALL":
      return [
        { field: "statusCode", description: "HTTP status code (number)" },
        { field: "body", description: "Raw response body (string, max 32 KB)" },
        { field: "json", description: "Parsed JSON body (if valid JSON)" },
        { field: "headers", description: "Allowlisted response headers" },
      ];
    case "GOOGLE_CONNECTOR":
      return [
        { field: "operation", description: "Executed Google connector operation" },
        { field: "providerResult", description: "Provider API response fields" },
      ];
    case "HUMAN_WAIT":
      return [
        { field: "status", description: "APPROVED or SIGNALLED" },
        { field: "decision", description: "APPROVE (for APPROVAL waits)" },
        { field: "signalName", description: "Matched signal name (for SIGNAL waits)" },
        { field: "comment", description: "Optional operator comment" },
        { field: "respondedByEmail", description: "Approver email address" },
      ];
    case "TRANSFORM":
      return [
        {
          field: "result",
          description: "Output of UPPERCASE, LOWERCASE, or CONCAT",
        },
        { field: "value", description: "Extracted value from JSON_EXTRACT" },
      ];
    case "ECHO":
      return [
        { field: "taskKey", description: "Echoed taskKey string" },
        { field: "input", description: "Echoed task config object" },
        { field: "upstream", description: "Merged upstream task outputs" },
      ];
    case "SIMULATED":
      return [
        { field: "status", description: "SIMULATED_OK on success" },
        { field: "taskKey", description: "Task key string" },
        { field: "attempt", description: "Successful attempt number" },
      ];
    case "NOOP":
      return [];
    case "IF_ELSE":
      return [
        { field: "result", description: "Boolean condition outcome" },
        { field: "branch", description: "\"true\" or \"false\"" },
        { field: "selectedLabel", description: "Selected branch label" },
      ];
    case "SWITCH":
      return [
        { field: "matched", description: "Whether a case matched" },
        { field: "branch", description: "Matched case name or defaultBranch" },
        { field: "matchedCase", description: "Matched case name or null" },
      ];
    case "MERGE":
      return [
        { field: "mode", description: "Merge strategy used" },
        { field: "sourceCount", description: "Number of merged upstream tasks" },
        { field: "merged", description: "Merged object or array" },
      ];
    case "LOOP":
      return [
        { field: "itemsProcessed", description: "Number of processed items" },
        { field: "results", description: "Collected/mapped/filtered items" },
        { field: "accumulator", description: "Sum/count accumulator" },
      ];
    case "WAIT":
      return [
        { field: "resumedByTimer", description: "True when resumed by durable timer" },
      ];
    case "CALL_WORKFLOW":
      return [
        { field: "childExecutionId", description: "Created child execution ID" },
        { field: "targetWorkflowId", description: "Invoked child workflow ID" },
        { field: "childStatus", description: "Initial child execution status" },
      ];
    case "DATA_MAP":
      return [
        { field: "mapped", description: "Mapped target object" },
        { field: "fieldCount", description: "Number of mapped fields" },
      ];
    case "CSV_PARSE":
      return [
        { field: "headers", description: "Parsed CSV header columns" },
        { field: "rows", description: "Parsed row objects" },
        { field: "rowCount", description: "Valid row count" },
      ];
    case "HTML_EXTRACT":
      return [
        { field: "extracted", description: "Extracted selector results" },
        { field: "selectorCount", description: "Number of selectors evaluated" },
      ];
  }
}

/**
 * Computes transitive upstream ancestor tasks for a given node (cycle-safe).
 */
export function getUpstreamAncestors(
  draft: DesignerDraft,
  nodeId: string,
): UpstreamOutputSuggestion[] {
  const nodeById = new Map(draft.nodes.map((n) => [n.id, n]));
  const parentsById = new Map<string, string[]>();
  for (const n of draft.nodes) parentsById.set(n.id, []);
  for (const edge of draft.edges) {
    if (nodeById.has(edge.source) && nodeById.has(edge.target)) {
      parentsById.get(edge.target)!.push(edge.source);
    }
  }

  const visited = new Set<string>([nodeId]);
  const queue = [...(parentsById.get(nodeId) ?? [])];
  const ancestors: DesignerNode[] = [];

  while (queue.length > 0) {
    const curId = queue.shift()!;
    if (visited.has(curId)) continue;
    visited.add(curId);
    const node = nodeById.get(curId);
    if (node) {
      ancestors.push(node);
      for (const p of parentsById.get(curId) ?? []) {
        if (!visited.has(p)) queue.push(p);
      }
    }
  }

  return ancestors.map((node) => ({
    taskKey: node.taskKey.trim() || node.id,
    taskName: node.name,
    taskType: node.taskType,
    fields: getTaskOutputSchemaFields(node.taskType),
  }));
}

export const HTTP_CALL_SNIPPETS: Array<{
  id: string;
  label: string;
  method: HttpMethod;
  url: string;
  headersJson: string;
  bodyText: string;
}> = [
  {
    id: "http-get-json",
    label: "GET JSON API",
    method: "GET",
    url: "https://api.example.com/v1/resource",
    headersJson: JSON.stringify({ Accept: "application/json" }, null, 2),
    bodyText: "",
  },
  {
    id: "http-post-secret",
    label: "POST + Tenant Secret",
    method: "POST",
    url: "https://api.example.com/v1/webhook",
    headersJson: JSON.stringify(
      {
        Authorization: "Bearer {{secret:API_TOKEN}}",
        "Content-Type": "application/json",
      },
      null,
      2,
    ),
    bodyText: JSON.stringify({ event: "workflow.triggered" }, null, 2),
  },
];

export const TRANSFORM_SNIPPETS: Array<{
  id: string;
  label: string;
  rawConfigJson: string;
}> = [
  {
    id: "transform-pick",
    label: "PICK_KEYS",
    rawConfigJson: JSON.stringify(
      { operation: "PICK_KEYS", keys: ["statusCode", "body"] },
      null,
      2,
    ),
  },
  {
    id: "transform-concat",
    label: "CONCAT",
    rawConfigJson: JSON.stringify(
      { operation: "CONCAT", delimiter: " | ", parts: ["prefix", "value"] },
      null,
      2,
    ),
  },
  {
    id: "transform-json-extract",
    label: "JSON_EXTRACT",
    rawConfigJson: JSON.stringify(
      {
        operation: "JSON_EXTRACT",
        source: "{\"data\":{\"id\":42}}",
        path: "data.id",
        required: true,
      },
      null,
      2,
    ),
  },
];

export const WHEN_PREDICATE_SNIPPETS: Array<{
  id: string;
  label: string;
  whenJson: string;
}> = [
  {
    id: "when-eq",
    label: "EQ (statusCode == 200)",
    whenJson: JSON.stringify(
      {
        operator: "EQ",
        left: "{{tasks.prev_step.output.statusCode}}",
        right: 200,
      },
      null,
      2,
    ),
  },
  {
    id: "when-exists",
    label: "EXISTS (field present)",
    whenJson: JSON.stringify(
      {
        operator: "EXISTS",
        left: "{{tasks.prev_step.output.body}}",
      },
      null,
      2,
    ),
  },
];

export function classifyTaskFailure(
  errorMessage?: string | null,
): TaskFailureDiagnosis | null {
  if (!errorMessage || !errorMessage.trim()) return null;
  const msg = errorMessage.toLowerCase();

  if (msg.includes("ssrf")) {
    return {
      category: "SSRF_POLICY",
      label: "SSRF / Network Policy",
      guidance:
        "Outbound URLs must use http/https, resolve to public IPs, and avoid localhost, private ranges, or embedded credentials.",
      actionLabel: "Review HTTP Boundaries",
      actionHref: "/integrations",
    };
  }
  if (
    msg.includes("unowned secret") ||
    msg.includes("unavailable or unowned secret") ||
    msg.includes("secretresolution") ||
    msg.includes("secret placeholder") ||
    msg.includes("reference secrets") ||
    msg.includes("secret not found")
  ) {
    return {
      category: "SECRET_ERROR",
      label: "Secret Resolution",
      guidance:
        "Verify the referenced {{secret:KEY}} exists in Tenant Secrets and is used only in HTTP_CALL headers or body.",
      actionLabel: "Manage Tenant Secrets",
      actionHref: "/organization",
    };
  }
  if (msg.includes("dataflow") || msg.includes("{{tasks")) {
    return {
      category: "DATAFLOW_ERROR",
      label: "Dataflow Expression",
      guidance:
        "Ensure {{tasks.<key>.output.<field>}} references an upstream ancestor taskKey and a valid output field.",
      actionLabel: "Open Designer",
      actionHref: "/designer",
    };
  }
  if (msg.includes("timed out") || msg.includes("timeout")) {
    return {
      category: "TIMEOUT",
      label: "Task Timeout",
      guidance:
        "Increase task timeoutMs (100–300,000 ms) or verify downstream endpoint latency.",
      actionLabel: "Open Designer",
      actionHref: "/designer",
    };
  }
  if (
    msg.includes("http_call") ||
    msg.includes("network error") ||
    msg.includes("concurrency pool") ||
    msg.includes("status 4") ||
    msg.includes("status 5")
  ) {
    return {
      category: "NETWORK_HTTP",
      label: "HTTP / Network Failure",
      guidance:
        "Inspect the target endpoint availability, status code, and retryPolicy backoff settings.",
      actionLabel: "Review HTTP Boundaries",
      actionHref: "/integrations",
    };
  }
  if (
    msg.includes("unsupported transform") ||
    msg.includes("requires a non-blank") ||
    msg.includes("invalid json") ||
    msg.includes("path not found")
  ) {
    return {
      category: "CONFIGURATION",
      label: "Task Configuration",
      guidance:
        "Check task config fields and supported operations in Workflow Designer.",
      actionLabel: "Open Designer",
      actionHref: "/designer",
    };
  }
  return {
    category: "EXECUTION",
    label: "Execution Failure",
    guidance:
      "Inspect correlated trace events or retry the workflow execution once the underlying cause is resolved.",
  };
}

function parseSanitizedObject(
  raw: string | undefined,
): Record<string, unknown> | undefined {
  const parsed = tryParseJsonObject(raw);
  if (!parsed.ok || !parsed.value) return undefined;
  const sanitized = sanitizeJsonPayload(JSON.stringify(parsed.value), 65_536);
  if (!sanitized) return undefined;
  try {
    const obj: unknown = JSON.parse(sanitized.formatted);
    if (obj && typeof obj === "object" && !Array.isArray(obj)) {
      return obj as Record<string, unknown>;
    }
  } catch {
    // Fallback to raw parsed object if truncated
  }
  return parsed.value;
}

export function buildSanitizedTaskConfigSnippet(
  node: DesignerNode,
): Record<string, unknown> {
  let config: Record<string, unknown> | undefined;
  if (node.taskType === "HTTP_CALL") {
    const httpCfg: Record<string, unknown> = {
      method: node.config.method ?? "GET",
      url: sanitizeDisplayText(node.config.url?.trim() ?? ""),
    };
    const safeHeaders = parseSanitizedObject(node.config.headersJson);
    if (safeHeaders) {
      httpCfg.headers = safeHeaders;
    }
    if (node.config.bodyText && node.config.bodyText.trim() !== "") {
      httpCfg.body = sanitizeDisplayText(node.config.bodyText);
    }
    config = httpCfg;
  } else {
    config = parseSanitizedObject(node.config.rawConfigJson);
  }

  const when = parseSanitizedObject(node.whenJson);

  return {
    taskKey: node.taskKey.trim(),
    name: node.name.trim(),
    taskType: node.taskType,
    joinPolicy: node.joinPolicy,
    timeoutMs: node.timeoutMs,
    maxRetries: node.maxRetries,
    retryPolicy: node.retryPolicy,
    ...(config ? { config } : {}),
    ...(when ? { when } : {}),
  };
}
