import type { AgentMessage } from "../../types/agent.ts";
import type { WorkflowTaskNode } from "../../types/graph.ts";
import type { WorkflowExecution } from "../../types/workflow.ts";

/**
 * Authoritative backend TaskStatus values from orchestrator-service
 * (TaskStatus.java), plus "HISTORICAL" used for read-only pinned version views.
 */
export type CanonicalTaskStatus =
  | "PENDING"
  | "RUNNING"
  | "RETRYING"
  | "COMPLETED"
  | "FAILED"
  | "SKIPPED"
  | "CANCELLED"
  | "HISTORICAL";

export const BACKEND_TASK_STATUSES: readonly Exclude<
  CanonicalTaskStatus,
  "HISTORICAL"
>[] = [
  "RUNNING",
  "RETRYING",
  "FAILED",
  "PENDING",
  "COMPLETED",
  "SKIPPED",
  "CANCELLED",
];

export type GraphLayoutDirection = "LR" | "TB";
export type GraphDensity = "standard" | "compact";

export const DENSE_GRAPH_TASK_THRESHOLD = 12;

export function normalizeTaskStatus(status?: string | null): CanonicalTaskStatus {
  const upper = (status ?? "PENDING").trim().toUpperCase();
  switch (upper) {
    case "PENDING":
    case "RUNNING":
    case "RETRYING":
    case "COMPLETED":
    case "FAILED":
    case "SKIPPED":
    case "CANCELLED":
    case "HISTORICAL":
      return upper;
    default:
      return "PENDING";
  }
}

export function recommendGraphDensity(taskCount: number): GraphDensity {
  return taskCount >= DENSE_GRAPH_TASK_THRESHOLD ? "compact" : "standard";
}

export interface TaskVisualStyle {
  borderClass: string;
  minimapColor: string;
  accentHex: string;
}

export function resolveTaskVisualStyle(
  status?: string | null,
): TaskVisualStyle {
  switch (normalizeTaskStatus(status)) {
    case "COMPLETED":
      return {
        borderClass: "border-[#3D9970]/45",
        minimapColor: "#5CC293",
        accentHex: "#3D9970",
      };
    case "RUNNING":
      return {
        borderClass: "border-[#5C85A6]/60",
        minimapColor: "#7BA6C9",
        accentHex: "#5C85A6",
      };
    case "RETRYING":
      return {
        borderClass: "border-[#D6A35D]/60",
        minimapColor: "#E4B87A",
        accentHex: "#D6A35D",
      };
    case "FAILED":
      return {
        borderClass: "border-[#D96C6C]/60",
        minimapColor: "#E88B8B",
        accentHex: "#D96C6C",
      };
    case "SKIPPED":
    case "CANCELLED":
      return {
        borderClass: "border-[#30363D] opacity-85",
        minimapColor: "#636C76",
        accentHex: "#636C76",
      };
    case "HISTORICAL":
      return {
        borderClass: "border-amber-500/35",
        minimapColor: "#D6A35D",
        accentHex: "#9AA3AD",
      };
    case "PENDING":
    default:
      return {
        borderClass: "border-[#30363D]",
        minimapColor: "#4B535D",
        accentHex: "#525B66",
      };
  }
}

export interface OrchestrationEdgeStyle {
  stroke: string;
  strokeWidth: number;
  animated: boolean;
  dashed: boolean;
}

export function resolveEdgeVisualStyle(
  sourceStatus: CanonicalTaskStatus,
  targetStatus: CanonicalTaskStatus,
  options: {
    inLineage?: boolean;
    dimmed?: boolean;
    hasHandoff?: boolean;
  } = {},
): OrchestrationEdgeStyle {
  const { inLineage = false, dimmed = false, hasHandoff = false } = options;

  if (inLineage) {
    return {
      stroke: "#4FB8A9",
      strokeWidth: 2.25,
      animated: targetStatus === "RUNNING" || targetStatus === "RETRYING",
      dashed: targetStatus === "SKIPPED" || targetStatus === "CANCELLED",
    };
  }

  if (dimmed) {
    return {
      stroke: "#2A3038",
      strokeWidth: 1.25,
      animated: false,
      dashed: false,
    };
  }

  if (targetStatus === "SKIPPED" || targetStatus === "CANCELLED") {
    return {
      stroke: "#4A525C",
      strokeWidth: 1.25,
      animated: false,
      dashed: true,
    };
  }

  if (sourceStatus === "FAILED") {
    return {
      stroke: "#D96C6C",
      strokeWidth: 1.75,
      animated: false,
      dashed: false,
    };
  }

  if (
    sourceStatus === "COMPLETED" &&
    (targetStatus === "RUNNING" || targetStatus === "RETRYING")
  ) {
    return {
      stroke: targetStatus === "RETRYING" ? "#D6A35D" : "#7BA6C9",
      strokeWidth: 2,
      animated: true,
      dashed: false,
    };
  }

  if (sourceStatus === "COMPLETED" && targetStatus === "COMPLETED") {
    return {
      stroke: hasHandoff ? "#4FB8A9" : "#3D9970",
      strokeWidth: hasHandoff ? 2 : 1.75,
      animated: false,
      dashed: false,
    };
  }

  return {
    stroke: hasHandoff ? "#2F8F83" : "#414850",
    strokeWidth: hasHandoff ? 1.75 : 1.5,
    animated: false,
    dashed: false,
  };
}

export interface OrchestrationGraphNode {
  task: WorkflowTaskNode;
  taskKey: string;
  status: CanonicalTaskStatus;
  depth: number;
  lane: number;
  x: number;
  y: number;
  upstreamCount: number;
  downstreamCount: number;
  hasCondition: boolean;
}

export interface OrchestrationGraphEdge {
  id: string;
  sourceTaskKey: string;
  targetTaskKey: string;
  sourceTaskId: number;
  targetTaskId: number;
  sourceStatus: CanonicalTaskStatus;
  targetStatus: CanonicalTaskStatus;
  handoffCount: number;
  handoffLabel: string | null;
}

export interface OrchestrationProgressSummary {
  total: number;
  counts: Record<CanonicalTaskStatus, number>;
  completedCount: number;
  activeCount: number;
  failedCount: number;
  terminalCount: number;
  progressPercent: number;
  maxDepth: number;
  maxWidth: number;
  isDense: boolean;
  isExplicitDag: boolean;
}

export interface OrchestrationGraphModel {
  nodes: OrchestrationGraphNode[];
  edges: OrchestrationGraphEdge[];
  summary: OrchestrationProgressSummary;
}

export interface BuildOrchestrationGraphOptions {
  direction?: GraphLayoutDirection;
  density?: GraphDensity;
  handoffMessages?: AgentMessage[];
}

function resolveCanonicalKey(task: WorkflowTaskNode, idx: number): string {
  return task.taskKey && task.taskKey.trim() !== ""
    ? task.taskKey.trim()
    : `task-${task.executionOrder ?? idx + 1}`;
}

export function buildOrchestrationGraph(
  tasks: WorkflowTaskNode[],
  options: BuildOrchestrationGraphOptions = {},
): OrchestrationGraphModel {
  const emptyCounts: Record<CanonicalTaskStatus, number> = {
    PENDING: 0,
    RUNNING: 0,
    RETRYING: 0,
    COMPLETED: 0,
    FAILED: 0,
    SKIPPED: 0,
    CANCELLED: 0,
    HISTORICAL: 0,
  };

  if (!Array.isArray(tasks) || tasks.length === 0) {
    return {
      nodes: [],
      edges: [],
      summary: {
        total: 0,
        counts: emptyCounts,
        completedCount: 0,
        activeCount: 0,
        failedCount: 0,
        terminalCount: 0,
        progressPercent: 0,
        maxDepth: 0,
        maxWidth: 0,
        isDense: false,
        isExplicitDag: false,
      },
    };
  }

  const direction = options.direction ?? "LR";
  const density = options.density ?? recommendGraphDensity(tasks.length);
  const handoffMessages = options.handoffMessages ?? [];

  // Index handoff counts by "sourceTaskKey->targetTaskKey"
  const handoffsByEdge = new Map<string, AgentMessage[]>();
  for (const msg of handoffMessages) {
    if (!msg.sourceTaskKey || !msg.targetTaskKey) continue;
    const key = `${msg.sourceTaskKey}->${msg.targetTaskKey}`;
    const list = handoffsByEdge.get(key) ?? [];
    list.push(msg);
    handoffsByEdge.set(key, list);
  }

  const keyToTask = new Map<string, WorkflowTaskNode>();
  const orderedKeys: string[] = [];
  const originalIndex = new Map<string, number>();

  tasks.forEach((t, idx) => {
    const key = resolveCanonicalKey(t, idx);
    if (!keyToTask.has(key)) {
      keyToTask.set(key, t);
      orderedKeys.push(key);
      originalIndex.set(key, idx);
    }
  });

  const isExplicitDag = tasks.some((t) => Array.isArray(t.dependsOn));

  const upstreamByKey = new Map<string, string[]>();
  const downstreamByKey = new Map<string, string[]>();
  for (const k of orderedKeys) {
    upstreamByKey.set(k, []);
    downstreamByKey.set(k, []);
  }

  if (isExplicitDag) {
    for (const k of orderedKeys) {
      const t = keyToTask.get(k)!;
      const seen = new Set<string>();
      const validDeps: string[] = [];
      for (const rawDep of t.dependsOn ?? []) {
        if (typeof rawDep !== "string") continue;
        const dep = rawDep.trim();
        if (!dep || dep === k || !keyToTask.has(dep) || seen.has(dep)) continue;
        seen.add(dep);
        validDeps.push(dep);
      }
      upstreamByKey.set(k, validDeps);
      for (const dep of validDeps) {
        downstreamByKey.get(dep)!.push(k);
      }
    }
  } else {
    const sortedKeys = [...orderedKeys].sort((a, b) => {
      const ta = keyToTask.get(a)!;
      const tb = keyToTask.get(b)!;
      const oa = ta.executionOrder ?? originalIndex.get(a) ?? 0;
      const ob = tb.executionOrder ?? originalIndex.get(b) ?? 0;
      if (oa !== ob) return oa - ob;
      return ta.id - tb.id;
    });
    for (let i = 1; i < sortedKeys.length; i++) {
      const prev = sortedKeys[i - 1];
      const curr = sortedKeys[i];
      upstreamByKey.set(curr, [prev]);
      downstreamByKey.get(prev)!.push(curr);
    }
  }

  // Compute longest-path topological depth with cycle protection
  const depthMemo = new Map<string, number>();
  const visiting = new Set<string>();
  const computeDepth = (k: string): number => {
    const cached = depthMemo.get(k);
    if (cached !== undefined) return cached;
    if (visiting.has(k)) return 0;
    visiting.add(k);
    const deps = upstreamByKey.get(k) ?? [];
    let maxParent = -1;
    for (const dep of deps) {
      maxParent = Math.max(maxParent, computeDepth(dep));
    }
    visiting.delete(k);
    const depth = maxParent + 1;
    depthMemo.set(k, depth);
    return depth;
  };

  const layers = new Map<number, string[]>();
  let maxDepth = 0;
  for (const k of orderedKeys) {
    const d = computeDepth(k);
    maxDepth = Math.max(maxDepth, d);
    const bucket = layers.get(d) ?? [];
    bucket.push(k);
    layers.set(d, bucket);
  }

  // Barycenter ordering per layer to reduce edge crossings
  const laneByKey = new Map<string, number>();
  let maxWidth = 0;

  for (let d = 0; d <= maxDepth; d++) {
    const bucket = layers.get(d) ?? [];
    if (d === 0) {
      bucket.sort((a, b) => {
        const ta = keyToTask.get(a)!;
        const tb = keyToTask.get(b)!;
        const oa = ta.executionOrder ?? originalIndex.get(a) ?? 0;
        const ob = tb.executionOrder ?? originalIndex.get(b) ?? 0;
        if (oa !== ob) return oa - ob;
        return a.localeCompare(b);
      });
    } else {
      bucket.sort((a, b) => {
        const avgLane = (key: string): number => {
          const parents = upstreamByKey.get(key) ?? [];
          if (parents.length === 0) return Number.MAX_SAFE_INTEGER;
          let sum = 0;
          for (const p of parents) {
            sum += laneByKey.get(p) ?? 0;
          }
          return sum / parents.length;
        };
        const diff = avgLane(a) - avgLane(b);
        if (Math.abs(diff) > 1e-6) return diff;
        const ta = keyToTask.get(a)!;
        const tb = keyToTask.get(b)!;
        const oa = ta.executionOrder ?? originalIndex.get(a) ?? 0;
        const ob = tb.executionOrder ?? originalIndex.get(b) ?? 0;
        if (oa !== ob) return oa - ob;
        return a.localeCompare(b);
      });
    }
    maxWidth = Math.max(maxWidth, bucket.length);
    bucket.forEach((k, laneIdx) => laneByKey.set(k, laneIdx));
    layers.set(d, bucket);
  }

  // Spacing calibrated for standard vs compact density
  const colGap = direction === "LR" ? (density === "compact" ? 256 : 304) : (density === "compact" ? 232 : 272);
  const rowGap = direction === "LR" ? (density === "compact" ? 116 : 156) : (density === "compact" ? 140 : 176);

  const nodes: OrchestrationGraphNode[] = [];
  const counts: Record<CanonicalTaskStatus, number> = { ...emptyCounts };

  for (let d = 0; d <= maxDepth; d++) {
    const bucket = layers.get(d) ?? [];
    // Center each layer relative to the widest layer for balanced diamonds
    const centerOffset = ((maxWidth - bucket.length) / 2) * (direction === "LR" ? rowGap : colGap);
    bucket.forEach((k, laneIdx) => {
      const task = keyToTask.get(k)!;
      const status = normalizeTaskStatus(task.status);
      counts[status] += 1;

      const x =
        direction === "LR"
          ? 40 + d * colGap
          : 40 + laneIdx * colGap + centerOffset;
      const y =
        direction === "LR"
          ? 40 + laneIdx * rowGap + centerOffset
          : 40 + d * rowGap;

      const hasCondition = Boolean(
        task.whenJson &&
          task.whenJson.trim() !== "" &&
          task.whenJson.trim() !== "{}",
      );

      nodes.push({
        task,
        taskKey: k,
        status,
        depth: d,
        lane: laneIdx,
        x: Math.round(x),
        y: Math.round(y),
        upstreamCount: (upstreamByKey.get(k) ?? []).length,
        downstreamCount: (downstreamByKey.get(k) ?? []).length,
        hasCondition,
      });
    });
  }

  const edges: OrchestrationGraphEdge[] = [];
  for (const targetKey of orderedKeys) {
    const targetTask = keyToTask.get(targetKey)!;
    const targetStatus = normalizeTaskStatus(targetTask.status);
    for (const sourceKey of upstreamByKey.get(targetKey) ?? []) {
      const sourceTask = keyToTask.get(sourceKey)!;
      const sourceStatus = normalizeTaskStatus(sourceTask.status);
      const edgeId = `${sourceKey}->${targetKey}`;
      const edgeHandoffs = handoffsByEdge.get(edgeId) ?? [];
      const handoffLabel =
        edgeHandoffs.length === 0
          ? null
          : edgeHandoffs.length === 1
            ? "handoff"
            : `${edgeHandoffs.length} handoffs`;

      edges.push({
        id: edgeId,
        sourceTaskKey: sourceKey,
        targetTaskKey: targetKey,
        sourceTaskId: sourceTask.id,
        targetTaskId: targetTask.id,
        sourceStatus,
        targetStatus,
        handoffCount: edgeHandoffs.length,
        handoffLabel,
      });
    }
  }

  const total = nodes.length;
  const completedCount = counts.COMPLETED;
  const activeCount = counts.RUNNING + counts.RETRYING;
  const failedCount = counts.FAILED;
  const terminalCount = counts.COMPLETED + counts.SKIPPED;
  const progressPercent =
    total > 0 ? Math.round((terminalCount / total) * 100) : 0;

  return {
    nodes,
    edges,
    summary: {
      total,
      counts,
      completedCount,
      activeCount,
      failedCount,
      terminalCount,
      progressPercent,
      maxDepth,
      maxWidth,
      isDense: total >= DENSE_GRAPH_TASK_THRESHOLD,
      isExplicitDag,
    },
  };
}

export interface DependencyLineage {
  upstreamKeys: Set<string>;
  downstreamKeys: Set<string>;
  lineageEdgeIds: Set<string>;
}

/**
 * Traverses the full upstream ancestor chain and downstream dependent chain
 * from a selected task key so users can trace root causes and blast radius.
 */
export function computeDependencyLineage(
  edges: OrchestrationGraphEdge[],
  selectedTaskKey: string | null,
): DependencyLineage {
  const upstreamKeys = new Set<string>();
  const downstreamKeys = new Set<string>();
  const lineageEdgeIds = new Set<string>();

  if (!selectedTaskKey) {
    return { upstreamKeys, downstreamKeys, lineageEdgeIds };
  }

  const parentsOf = new Map<string, OrchestrationGraphEdge[]>();
  const childrenOf = new Map<string, OrchestrationGraphEdge[]>();
  for (const edge of edges) {
    const pList = parentsOf.get(edge.targetTaskKey) ?? [];
    pList.push(edge);
    parentsOf.set(edge.targetTaskKey, pList);

    const cList = childrenOf.get(edge.sourceTaskKey) ?? [];
    cList.push(edge);
    childrenOf.set(edge.sourceTaskKey, cList);
  }

  // BFS upstream
  const upQueue: string[] = [selectedTaskKey];
  const upVisited = new Set<string>([selectedTaskKey]);
  while (upQueue.length > 0) {
    const curr = upQueue.shift()!;
    for (const edge of parentsOf.get(curr) ?? []) {
      lineageEdgeIds.add(edge.id);
      if (!upVisited.has(edge.sourceTaskKey)) {
        upVisited.add(edge.sourceTaskKey);
        upstreamKeys.add(edge.sourceTaskKey);
        upQueue.push(edge.sourceTaskKey);
      }
    }
  }

  // BFS downstream
  const downQueue: string[] = [selectedTaskKey];
  const downVisited = new Set<string>([selectedTaskKey]);
  while (downQueue.length > 0) {
    const curr = downQueue.shift()!;
    for (const edge of childrenOf.get(curr) ?? []) {
      lineageEdgeIds.add(edge.id);
      if (!downVisited.has(edge.targetTaskKey)) {
        downVisited.add(edge.targetTaskKey);
        downstreamKeys.add(edge.targetTaskKey);
        downQueue.push(edge.targetTaskKey);
      }
    }
  }

  return { upstreamKeys, downstreamKeys, lineageEdgeIds };
}

export interface OrchestrationFilterCriteria {
  query?: string;
  statusFilter?: CanonicalTaskStatus | "ALL";
}

export function filterOrchestrationNodes(
  nodes: OrchestrationGraphNode[],
  criteria: OrchestrationFilterCriteria,
): Set<string> {
  const q = (criteria.query ?? "").trim().toLowerCase();
  const statusFilter = criteria.statusFilter ?? "ALL";
  const matched = new Set<string>();

  for (const node of nodes) {
    if (statusFilter !== "ALL" && node.status !== statusFilter) {
      continue;
    }
    if (q !== "") {
      const hay = [
        node.task.name,
        node.taskKey,
        node.task.taskType ?? "",
        node.task.agentKey ?? "",
      ]
        .join(" ")
        .toLowerCase();
      if (!hay.includes(q)) {
        continue;
      }
    }
    matched.add(node.taskKey);
  }

  return matched;
}

export function filterHandoffsForExecution(
  handoffMessages: AgentMessage[] | undefined,
  executionId: number | null,
): AgentMessage[] {
  if (executionId === null || !Array.isArray(handoffMessages)) {
    return [];
  }
  return handoffMessages.filter((m) => m.executionId === executionId);
}

export interface ExecutionContextDescriptor {
  kind: "selected_execution" | "latest_execution" | "historical_version" | "definition_only";
  label: string;
  sublabel: string;
  status?: string;
  executionId: number | null;
}

export function describeExecutionContext(params: {
  workflowStatus?: string;
  selectedExecution?: WorkflowExecution | null;
  latestExecution?: WorkflowExecution | null;
  inspectedVersionNumber?: number | null;
  currentVersionNumber?: number | null;
}): ExecutionContextDescriptor {
  const {
    workflowStatus,
    selectedExecution,
    latestExecution,
    inspectedVersionNumber,
    currentVersionNumber,
  } = params;

  if (selectedExecution) {
    const verPart =
      selectedExecution.versionNumber != null
        ? `v${selectedExecution.versionNumber}`
        : null;
    const genPart =
      selectedExecution.executionGeneration != null
        ? `gen ${selectedExecution.executionGeneration}`
        : null;
    const meta = [verPart, genPart].filter(Boolean).join(" · ");
    return {
      kind: "selected_execution",
      label: `Execution #${selectedExecution.id}`,
      sublabel: meta
        ? `Selected historical/runtime execution (${meta})`
        : "Selected execution runtime state",
      status: selectedExecution.status,
      executionId: selectedExecution.id,
    };
  }

  if (inspectedVersionNumber != null) {
    return {
      kind: "historical_version",
      label: `Pinned Definition v${inspectedVersionNumber}`,
      sublabel: currentVersionNumber
        ? `Read-only version snapshot (current workflow version is v${currentVersionNumber})`
        : "Read-only historical version snapshot",
      status: "HISTORICAL",
      executionId: null,
    };
  }

  if (latestExecution && workflowStatus !== "CREATED") {
    const verPart =
      latestExecution.versionNumber != null
        ? `v${latestExecution.versionNumber}`
        : null;
    const genPart =
      latestExecution.executionGeneration != null
        ? `gen ${latestExecution.executionGeneration}`
        : null;
    const meta = [verPart, genPart].filter(Boolean).join(" · ");
    return {
      kind: "latest_execution",
      label: `Latest Execution #${latestExecution.id}`,
      sublabel: meta
        ? `Live workflow task state (${meta})`
        : "Live workflow task state",
      status: workflowStatus ?? latestExecution.status,
      executionId: latestExecution.id,
    };
  }

  return {
    kind: "definition_only",
    label: "Workflow Definition",
    sublabel:
      workflowStatus === "CREATED"
        ? "Workflow has not started executing yet"
        : "No execution records available yet",
    status: workflowStatus ?? "CREATED",
    executionId: null,
  };
}
