import type {
  WorkflowExecution,
  WorkflowVersionDefinition,
  WorkflowVersionDetail,
  WorkflowVersionTaskSpec,
} from "../../types/workflow";
import type { WorkflowTaskNode } from "../../types/graph";
import type {
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  DesignerNodeConfig,
  DesignerTaskType,
  HttpMethod,
  JoinPolicy,
  TaskPriority,
} from "./types";
import { validateDesignerDraft, wouldCreateCycle } from "./validation.ts";
import { sanitizeDisplayText } from "../../utils/workflowDetailHelpers.ts";

const MAX_IMPORT_BYTES = 512 * 1024;

const ALLOWED_TASK_TYPES = new Set<DesignerTaskType>([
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

const ALLOWED_PRIORITIES = new Set<TaskPriority>([
  "LOW",
  "NORMAL",
  "HIGH",
  "CRITICAL",
]);

const ALLOWED_HTTP_METHODS = new Set<HttpMethod>([
  "GET",
  "POST",
  "PUT",
  "PATCH",
  "DELETE",
]);

const SENSITIVE_KEY_PATTERN =
  /^(authorization|x-api-key|api[_-]?key|password|passwd|pwd|secret|token|jwt|private[_-]?key|credentials?)$/i;

function computeDepths(tasks: WorkflowVersionTaskSpec[]): Map<string, number> {
  const byKey = new Map(tasks.map((t) => [t.taskKey, t]));
  const memo = new Map<string, number>();

  const depthOf = (key: string, visiting = new Set<string>()): number => {
    const cached = memo.get(key);
    if (cached !== undefined) return cached;
    if (visiting.has(key)) return 0;
    visiting.add(key);
    const task = byKey.get(key);
    const deps = task?.dependsOn ?? [];
    let maxParent = -1;
    for (const dep of deps) {
      if (byKey.has(dep)) {
        maxParent = Math.max(maxParent, depthOf(dep, visiting));
      }
    }
    visiting.delete(key);
    const d = maxParent + 1;
    memo.set(key, d);
    return d;
  };

  for (const t of tasks) {
    depthOf(t.taskKey);
  }
  return memo;
}

function toDesignerNodeConfig(
  taskType: DesignerTaskType,
  rawConfig?: Record<string, unknown> | null,
): DesignerNodeConfig {
  if (!rawConfig || Object.keys(rawConfig).length === 0) {
    return {};
  }
  if (taskType === "HTTP_CALL") {
    const methodRaw = String(rawConfig.method ?? "GET").toUpperCase() as HttpMethod;
    const method = ALLOWED_HTTP_METHODS.has(methodRaw) ? methodRaw : "GET";
    const url = typeof rawConfig.url === "string" ? rawConfig.url : "";
    const headersObj =
      rawConfig.headers && typeof rawConfig.headers === "object"
        ? rawConfig.headers
        : null;
    const headersJson = headersObj ? JSON.stringify(headersObj, null, 2) : "";
    const bodyText =
      rawConfig.body === undefined || rawConfig.body === null
        ? ""
        : typeof rawConfig.body === "string"
          ? rawConfig.body
          : JSON.stringify(rawConfig.body, null, 2);
    return { method, url, headersJson, bodyText };
  }
  if (taskType === "GOOGLE_CONNECTOR") {
    const parameters =
      rawConfig.parameters && typeof rawConfig.parameters === "object"
        ? rawConfig.parameters
        : {};
    return {
      connectionId: rawConfig.connectionId != null ? String(rawConfig.connectionId) : "",
      operation: typeof rawConfig.operation === "string" ? rawConfig.operation : "",
      parametersJson: JSON.stringify(parameters, null, 2),
    };
  }
  if (taskType === "HUMAN_WAIT") {
    const wtRaw = String(rawConfig.waitType ?? "APPROVAL").toUpperCase();
    const waitType: "APPROVAL" | "SIGNAL" =
      wtRaw === "SIGNAL" ? "SIGNAL" : "APPROVAL";
    const prompt = typeof rawConfig.prompt === "string" ? rawConfig.prompt : "";
    const expectedSignalName =
      typeof rawConfig.expectedSignalName === "string"
        ? rawConfig.expectedSignalName
        : "";
    const timeoutSeconds =
      typeof rawConfig.timeoutSeconds === "number"
        ? String(rawConfig.timeoutSeconds)
        : "";
    return { waitType, prompt, expectedSignalName, timeoutSeconds };
  }
  return { rawConfigJson: JSON.stringify(rawConfig, null, 2) };
}

export function definitionToDesignerDraft(
  definition: WorkflowVersionDefinition,
): DesignerDraft {
  const tasks = Array.isArray(definition.tasks) ? definition.tasks : [];
  const depths = computeDepths(tasks);
  const layerCounts = new Map<number, number>();
  const keyToNodeId = new Map<string, string>();

  const nodes: DesignerNode[] = tasks.map((task, idx) => {
    const nodeId = `node-${idx + 1}`;
    const taskKey = task.taskKey || `task-${idx + 1}`;
    keyToNodeId.set(taskKey, nodeId);

    const depth = depths.get(taskKey) ?? 0;
    const row = layerCounts.get(depth) ?? 0;
    layerCounts.set(depth, row + 1);

    const rawType = String(task.taskType ?? "NOOP").toUpperCase() as DesignerTaskType;
    const taskType = ALLOWED_TASK_TYPES.has(rawType) ? rawType : "NOOP";
    const joinPolicy: JoinPolicy =
      task.joinPolicy === "ANY_SUCCESS" ? "ANY_SUCCESS" : "ALL_SUCCESS";

    const rawPriority = String(task.priority ?? "NORMAL").toUpperCase() as TaskPriority;
    const priority = ALLOWED_PRIORITIES.has(rawPriority) ? rawPriority : "NORMAL";

    return {
      id: nodeId,
      taskKey,
      name: task.name || taskKey,
      taskType,
      position: { x: 100 + depth * 280, y: 90 + row * 150 },
      joinPolicy,
      ...(priority !== "NORMAL" ? { priority } : {}),
      timeoutMs: typeof task.timeoutMs === "number" ? task.timeoutMs : 30_000,
      maxRetries: typeof task.maxRetries === "number" ? task.maxRetries : 2,
      retryPolicy: task.retryPolicy ? { ...task.retryPolicy } : {},
      config: toDesignerNodeConfig(taskType, task.config),
      whenJson:
        task.when && Object.keys(task.when).length > 0
          ? JSON.stringify(task.when, null, 2)
          : "",
      ...(typeof task.agentKey === "string" && task.agentKey.trim() !== ""
        ? { agentKey: task.agentKey.trim() }
        : {}),
    };
  });

  const edges: DesignerEdge[] = [];
  for (const task of tasks) {
    const targetId = keyToNodeId.get(task.taskKey);
    if (!targetId || !Array.isArray(task.dependsOn)) continue;
    for (const depKey of task.dependsOn) {
      const sourceId = keyToNodeId.get(depKey);
      if (sourceId && sourceId !== targetId) {
        edges.push({
          id: `edge-${sourceId}-${targetId}`,
          source: sourceId,
          target: targetId,
        });
      }
    }
  }

  return {
    name: definition.name ?? "",
    goal: definition.goal ?? "",
    dependsOnWorkflowId:
      typeof definition.dependsOnWorkflowId === "number" && Number.isFinite(definition.dependsOnWorkflowId)
        ? definition.dependsOnWorkflowId
        : null,
    autoTriggerOnDependency: definition.autoTriggerOnDependency === true,
    nodes,
    edges,
  };
}

export function workflowVersionToDesignerDraft(
  detail: WorkflowVersionDetail,
): DesignerDraft {
  return definitionToDesignerDraft(detail.definition);
}

/**
 * Converts an immutable WorkflowVersionDefinition into WorkflowTask[] for
 * read-only historical graph and inspector rendering on /workflows/[id].
 */
export function versionDefinitionToTasks(
  definition: WorkflowVersionDefinition,
): WorkflowTaskNode[] {
  return (definition.tasks ?? []).map((t, idx) => ({
    id: idx + 1,
    taskKey: t.taskKey,
    name: t.name,
    taskType: t.taskType,
    agentKey:
      typeof t.agentKey === "string" && t.agentKey.trim() !== ""
        ? t.agentKey.trim()
        : null,
    status: "HISTORICAL",
    executionOrder: t.executionOrder ?? idx + 1,
    dependsOn: t.dependsOn ?? [],
    configJson: t.config ? JSON.stringify(t.config) : null,
    whenJson: t.when ? JSON.stringify(t.when) : null,
    joinPolicy: t.joinPolicy ?? "ALL_SUCCESS",
    retryPolicyJson: t.retryPolicy ? JSON.stringify(t.retryPolicy) : null,
    timeoutMs: t.timeoutMs ?? 30_000,
    maxRetries: t.maxRetries ?? 2,
    retryCount: 0,
  }));
}

function sanitizeExportValue(value: unknown): unknown {
  if (typeof value === "string") {
    // Strip accidental JWT tokens while preserving {{secret:...}} placeholders
    if (/^eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}$/.test(value.trim())) {
      return "[REDACTED_JWT]";
    }
    return value;
  }
  if (Array.isArray(value)) {
    return value.map(sanitizeExportValue);
  }
  if (value && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (SENSITIVE_KEY_PATTERN.test(k) && typeof v === "string" && !v.includes("{{secret:")) {
        out[k] = "[REDACTED]";
      } else {
        out[k] = sanitizeExportValue(v);
      }
    }
    return out;
  }
  return value;
}

export interface ExportedWorkflowDocument {
  schemaVersion: 1;
  name: string;
  goal: string;
  tasks: WorkflowVersionTaskSpec[];
}

export function exportWorkflowDraftToJson(draft: DesignerDraft): string {
  const keyById = new Map(draft.nodes.map((n) => [n.id, n.taskKey]));
  const tasks: WorkflowVersionTaskSpec[] = draft.nodes.map((node) => {
    const dependsOn = draft.edges
      .filter((e) => e.target === node.id)
      .map((e) => keyById.get(e.source))
      .filter((k): k is string => Boolean(k));

    let config: Record<string, unknown> | undefined;
    if (node.taskType === "HTTP_CALL") {
      const cfg: Record<string, unknown> = {
        method: node.config.method ?? "GET",
        url: sanitizeDisplayText((node.config.url ?? "").trim()),
      };
      if (node.config.headersJson?.trim()) {
        try {
          cfg.headers = sanitizeExportValue(JSON.parse(node.config.headersJson));
        } catch {
          cfg.headers = {};
        }
      }
      if (node.config.bodyText?.trim()) {
        cfg.body = sanitizeDisplayText(
          String(sanitizeExportValue(node.config.bodyText)),
        );
      }
      config = cfg;
    } else if (node.taskType === "GOOGLE_CONNECTOR") {
      let parameters: Record<string, unknown> = {};
      if (node.config.parametersJson?.trim()) {
        try {
          parameters = sanitizeExportValue(JSON.parse(node.config.parametersJson)) as Record<string, unknown>;
        } catch {
          parameters = {};
        }
      }
      config = {
        connectionId: Number(node.config.connectionId),
        operation: sanitizeDisplayText((node.config.operation ?? "").trim()),
        parameters,
      };
    } else if (node.taskType === "HUMAN_WAIT") {
      const waitType = node.config.waitType ?? "APPROVAL";
      const cfg: Record<string, unknown> = {
        waitType,
        prompt: sanitizeDisplayText((node.config.prompt ?? "").trim()),
      };
      if (waitType === "SIGNAL" && node.config.expectedSignalName?.trim()) {
        cfg.expectedSignalName = node.config.expectedSignalName.trim();
      }
      if (node.config.timeoutSeconds?.trim()) {
        const sec = Number(node.config.timeoutSeconds.trim());
        if (Number.isInteger(sec)) {
          cfg.timeoutSeconds = sec;
        }
      }
      config = cfg;
    } else if (node.config.rawConfigJson?.trim()) {
      try {
        config = sanitizeExportValue(
          JSON.parse(node.config.rawConfigJson),
        ) as Record<string, unknown>;
      } catch {
        config = undefined;
      }
    }

    let when: Record<string, unknown> | undefined;
    if (node.whenJson.trim()) {
      try {
        when = sanitizeExportValue(
          JSON.parse(node.whenJson),
        ) as Record<string, unknown>;
      } catch {
        when = undefined;
      }
    }

    const retryPolicy =
      node.retryPolicy &&
      Object.values(node.retryPolicy).some((v) => v !== undefined)
        ? node.retryPolicy
        : undefined;

    return {
      taskKey: node.taskKey,
      name: node.name,
      taskType: node.taskType,
      dependsOn,
      ...(config ? { config } : {}),
      ...(when ? { when } : {}),
      joinPolicy: node.joinPolicy,
      ...(node.priority ? { priority: node.priority } : {}),
      timeoutMs: node.timeoutMs,
      maxRetries: node.maxRetries,
      ...(retryPolicy ? { retryPolicy } : {}),
      ...(node.agentKey && node.agentKey.trim() !== ""
        ? { agentKey: node.agentKey.trim() }
        : {}),
    };
  });

  const doc: ExportedWorkflowDocument = {
    schemaVersion: 1,
    name: draft.name.trim(),
    goal: draft.goal.trim(),
    tasks,
  };
  return JSON.stringify(doc, null, 2);
}

export interface ImportWorkflowResult {
  draft?: DesignerDraft;
  error?: string;
}

export function parseAndValidateWorkflowImportJson(
  raw: string,
): ImportWorkflowResult {
  if (!raw.trim()) {
    return { error: "Import JSON is empty." };
  }
  if (new TextEncoder().encode(raw).length > MAX_IMPORT_BYTES) {
    return { error: "Import JSON exceeds maximum allowed size (512 KB)." };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (err) {
    return {
      error: `Invalid JSON syntax: ${err instanceof Error ? err.message : "parse error"}`,
    };
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { error: "Workflow JSON must be an object." };
  }
  const obj = parsed as Record<string, unknown>;
  if (obj.schemaVersion !== undefined && obj.schemaVersion !== 1) {
    return { error: `Unsupported workflow schemaVersion '${String(obj.schemaVersion)}'.` };
  }
  const name = typeof obj.name === "string" ? obj.name.trim() : "";
  const goal = typeof obj.goal === "string" ? obj.goal.trim() : "";
  if (!name) {
    return { error: "Imported workflow must include a non-empty 'name'." };
  }
  if (!goal) {
    return { error: "Imported workflow must include a non-empty 'goal'." };
  }
  if (!Array.isArray(obj.tasks) || obj.tasks.length === 0) {
    return { error: "Imported workflow must include a non-empty 'tasks' array." };
  }
  if (obj.tasks.length > 100) {
    return { error: "Imported workflow exceeds maximum 100 tasks." };
  }

  const seenKeys = new Set<string>();
  const normalizedTasks: WorkflowVersionTaskSpec[] = [];

  for (let i = 0; i < obj.tasks.length; i++) {
    const rawTask = obj.tasks[i];
    if (!rawTask || typeof rawTask !== "object" || Array.isArray(rawTask)) {
      return { error: `Task at index ${i} must be an object.` };
    }
    const t = rawTask as Record<string, unknown>;
    const taskKey = typeof t.taskKey === "string" ? t.taskKey.trim() : "";
    const taskName = typeof t.name === "string" ? t.name.trim() : "";
    const rawType = typeof t.taskType === "string" ? t.taskType.trim().toUpperCase() : "";

    if (!taskKey) {
      return { error: `Task at index ${i} is missing 'taskKey'.` };
    }
    if (seenKeys.has(taskKey)) {
      return { error: `Duplicate taskKey '${taskKey}' in imported JSON.` };
    }
    seenKeys.add(taskKey);

    if (!ALLOWED_TASK_TYPES.has(rawType as DesignerTaskType)) {
      return {
        error: `Task '${taskKey}' has unsupported taskType '${rawType || "(empty)"}'.`,
      };
    }

    const dependsOn = Array.isArray(t.dependsOn)
      ? t.dependsOn.map((d) => String(d).trim()).filter(Boolean)
      : [];

    normalizedTasks.push({
      taskKey,
      name: taskName || taskKey,
      taskType: rawType as DesignerTaskType,
      dependsOn,
      config:
        t.config && typeof t.config === "object" && !Array.isArray(t.config)
          ? (t.config as Record<string, unknown>)
          : undefined,
      when:
        t.when && typeof t.when === "object" && !Array.isArray(t.when)
          ? (t.when as Record<string, unknown>)
          : undefined,
      joinPolicy:
        t.joinPolicy === "ANY_SUCCESS" ? "ANY_SUCCESS" : "ALL_SUCCESS",
      ...(typeof t.priority === "string" &&
      ALLOWED_PRIORITIES.has(t.priority.trim().toUpperCase() as TaskPriority)
        ? { priority: t.priority.trim().toUpperCase() as TaskPriority }
        : {}),
      timeoutMs: typeof t.timeoutMs === "number" ? t.timeoutMs : 30_000,
      maxRetries: typeof t.maxRetries === "number" ? t.maxRetries : 2,
      retryPolicy:
        t.retryPolicy &&
        typeof t.retryPolicy === "object" &&
        !Array.isArray(t.retryPolicy)
          ? (t.retryPolicy as WorkflowVersionTaskSpec["retryPolicy"])
          : undefined,
      ...(typeof t.agentKey === "string" && t.agentKey.trim() !== ""
        ? { agentKey: t.agentKey.trim() }
        : {}),
    });
  }

  for (const t of normalizedTasks) {
    for (const dep of t.dependsOn ?? []) {
      if (!seenKeys.has(dep)) {
        return {
          error: `Task '${t.taskKey}' dependsOn unknown taskKey '${dep}'.`,
        };
      }
      if (dep === t.taskKey) {
        return { error: `Task '${t.taskKey}' cannot depend on itself.` };
      }
    }
  }

  const draft = definitionToDesignerDraft({ name, goal, tasks: normalizedTasks });
  for (const edge of draft.edges) {
    const otherEdges = draft.edges.filter((e) => e.id !== edge.id);
    if (wouldCreateCycle(draft.nodes, otherEdges, edge.source, edge.target)) {
      return { error: "Imported workflow DAG contains a cycle." };
    }
  }

  const report = validateDesignerDraft(draft);
  if (!report.valid) {
    const firstErr = report.issues.find((i) => i.severity === "error");
    return {
      error: firstErr
        ? `Validation failed: ${firstErr.message}`
        : `Validation failed with ${report.errorCount} error(s).`,
    };
  }

  return { draft };
}

export interface ScopedWorkflowExecution {
  workflowId: number;
  execution: WorkflowExecution;
}

/**
 * Ensures an execution summary is displayed only for the workflow that produced it.
 */
export function resolveScopedExecution(
  scoped: ScopedWorkflowExecution | null,
  activeWorkflowId: number | null,
): WorkflowExecution | null {
  if (!scoped || activeWorkflowId === null) {
    return null;
  }
  return scoped.workflowId === activeWorkflowId ? scoped.execution : null;
}
