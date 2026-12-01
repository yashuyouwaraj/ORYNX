import type { WorkflowTaskNode } from "../types/graph.ts";

const SENSITIVE_KEY_PATTERN =
  /(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|authorization|jwt|credentials?|cookie|x-api-key)/i;

const SECRET_REF_PATTERN = /^\{\{secret:[A-Za-z0-9._-]{1,64}\}\}$/;

export function sanitizeDisplayText(raw: string): string {
  return raw
    .replace(
      /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|$)/g,
      "[REDACTED_PRIVATE_KEY]",
    )
    .replace(
      /([a-zA-Z][a-zA-Z0-9+.-]*:\/\/)[^\s/@:]+:[^\s/@]+@/g,
      "$1[REDACTED]@",
    )
    .replace(
      /\b(Bearer|Basic)\s+[A-Za-z0-9\-._~+/]{6,}={0,2}/gi,
      "$1 [REDACTED]",
    )
    .replace(
      /eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g,
      "[REDACTED_JWT]",
    )
    .replace(
      /(\{\{secret:[A-Za-z0-9._-]{1,64}\}\})|\b(password|passwd|pwd|client[_-]?secret|secret|access[_-]?token|refresh[_-]?token|api[_-]?key|apikey|private[_-]?key|authorization|credentials?)\b(\s*[:=]\s*)(?:"([^"]*)"|'([^']*)'|([^\s,;}\]]+))/gi,
      (
        full,
        secretRef?: string,
        key?: string,
        sep?: string,
        dq?: string,
        sq?: string,
        bare?: string,
      ) => {
        if (secretRef) return secretRef;
        const val = dq ?? sq ?? bare ?? "";
        if (SECRET_REF_PATTERN.test(val.trim())) {
          return full;
        }
        return `${key ?? ""}${sep ?? "="}[REDACTED]`;
      },
    );
}

export function parseWorkflowIdParam(raw: string | undefined): number | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed <= 0) return null;
  return parsed;
}

export function formatDurationMs(
  startedAt?: number | null,
  completedAt?: number | null,
): string {
  if (
    startedAt === null ||
    startedAt === undefined ||
    completedAt === null ||
    completedAt === undefined
  ) {
    return "-";
  }
  const diff = Math.max(0, completedAt - startedAt);
  if (diff < 1000) return `${diff}ms`;
  if (diff < 60_000) return `${(diff / 1000).toFixed(2)}s`;
  const mins = Math.floor(diff / 60_000);
  const secs = ((diff % 60_000) / 1000).toFixed(1);
  return `${mins}m ${secs}s`;
}

export function formatEpochTimestamp(ts?: number | null): string {
  if (ts === null || ts === undefined || !Number.isFinite(ts)) {
    return "-";
  }
  return new Date(ts).toLocaleString();
}

function redactValue(value: unknown, depth = 0): unknown {
  if (depth > 8) return "[TRUNCATED_DEPTH]";
  if (Array.isArray(value)) {
    return value.slice(0, 100).map((item) => redactValue(item, depth + 1));
  }
  if (value !== null && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (SENSITIVE_KEY_PATTERN.test(k)) {
        if (typeof v === "string" && SECRET_REF_PATTERN.test(v.trim())) {
          out[k] = v;
        } else {
          out[k] = "[REDACTED]";
        }
      } else {
        out[k] = redactValue(v, depth + 1);
      }
    }
    return out;
  }
  if (typeof value === "string") {
    if (SECRET_REF_PATTERN.test(value.trim())) {
      return value;
    }
    return sanitizeDisplayText(value);
  }
  return value;
}

export interface SanitizedJsonResult {
  formatted: string;
  truncated: boolean;
}

export function sanitizeJsonPayload(
  raw: string | null | undefined,
  maxChars = 8192,
): SanitizedJsonResult | null {
  if (!raw || raw.trim() === "") return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    const redacted = redactValue(parsed);
    const pretty = JSON.stringify(redacted, null, 2);
    if (pretty.length > maxChars) {
      return {
        formatted: `${pretty.slice(0, maxChars)}\n... [truncated ${pretty.length - maxChars} chars]`,
        truncated: true,
      };
    }
    return { formatted: pretty, truncated: false };
  } catch {
    const scrubbed = sanitizeDisplayText(raw);
    if (scrubbed.length > maxChars) {
      return {
        formatted: `${scrubbed.slice(0, maxChars)}\n... [truncated]`,
        truncated: true,
      };
    }
    return { formatted: scrubbed, truncated: false };
  }
}

export interface ExecutionGraphLayoutItem {
  task: WorkflowTaskNode;
  x: number;
  y: number;
  depth: number;
}

export interface ExecutionGraphEdge {
  id: string;
  sourceTaskKey: string;
  targetTaskKey: string;
}

export function buildExecutionGraphLayout(tasks: WorkflowTaskNode[]): {
  items: ExecutionGraphLayoutItem[];
  edges: ExecutionGraphEdge[];
} {
  if (tasks.length === 0) {
    return { items: [], edges: [] };
  }

  const keyFor = (t: WorkflowTaskNode, idx: number) =>
    t.taskKey && t.taskKey.trim() !== "" ? t.taskKey.trim() : `task-${idx + 1}`;

  const keyToTask = new Map<string, WorkflowTaskNode>();
  const orderedKeys: string[] = [];
  tasks.forEach((t, idx) => {
    const k = keyFor(t, idx);
    keyToTask.set(k, t);
    orderedKeys.push(k);
  });

  const hasExplicitDeps = tasks.some(
    (t) => Array.isArray(t.dependsOn) && t.dependsOn.length > 0,
  );

  const depsMap = new Map<string, string[]>();
  const edges: ExecutionGraphEdge[] = [];

  if (hasExplicitDeps) {
    tasks.forEach((t, idx) => {
      const targetKey = keyFor(t, idx);
      const validDeps = (t.dependsOn ?? []).filter((d) => keyToTask.has(d) && d !== targetKey);
      depsMap.set(targetKey, validDeps);
      for (const dep of validDeps) {
        edges.push({
          id: `${dep}->${targetKey}`,
          sourceTaskKey: dep,
          targetTaskKey: targetKey,
        });
      }
    });
  } else {
    const sorted = [...tasks].sort(
      (a, b) => (a.executionOrder ?? 0) - (b.executionOrder ?? 0),
    );
    sorted.forEach((t, idx) => {
      const targetKey = keyFor(t, idx);
      if (idx === 0) {
        depsMap.set(targetKey, []);
      } else {
        const prevKey = keyFor(sorted[idx - 1], idx - 1);
        depsMap.set(targetKey, [prevKey]);
        edges.push({
          id: `${prevKey}->${targetKey}`,
          sourceTaskKey: prevKey,
          targetTaskKey: targetKey,
        });
      }
    });
  }

  // Compute depth (memoized with cycle guard)
  const depthMemo = new Map<string, number>();
  const visiting = new Set<string>();
  const getDepth = (k: string): number => {
    if (depthMemo.has(k)) return depthMemo.get(k)!;
    if (visiting.has(k)) return 0;
    visiting.add(k);
    const deps = depsMap.get(k) ?? [];
    const d =
      deps.length === 0
        ? 0
        : Math.max(...deps.map((dep) => getDepth(dep) + 1));
    visiting.delete(k);
    depthMemo.set(k, d);
    return d;
  };

  const laneCounters = new Map<number, number>();
  const items: ExecutionGraphLayoutItem[] = [];

  orderedKeys.forEach((k) => {
    const task = keyToTask.get(k)!;
    const depth = getDepth(k);
    const lane = laneCounters.get(depth) ?? 0;
    laneCounters.set(depth, lane + 1);
    items.push({
      task,
      depth,
      x: 40 + depth * 290,
      y: 40 + lane * 145,
    });
  });

  return { items, edges };
}
