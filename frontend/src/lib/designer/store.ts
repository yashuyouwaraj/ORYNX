import { create } from "zustand";
import type { WorkflowVersionDetail } from "../../types/workflow.ts";
import type {
  CreateWorkflowPayload,
  CreateWorkflowTaskPayload,
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  DesignerTaskType,
} from "./types.ts";
import { workflowVersionToDesignerDraft } from "./serialization.ts";
import { tryParseJsonObject, wouldCreateCycle } from "./validation.ts";

const MAX_HISTORY = 50;

function cloneDraft(draft: DesignerDraft): DesignerDraft {
  return {
    name: draft.name,
    goal: draft.goal,
    nodes: draft.nodes.map((n) => ({
      ...n,
      position: { ...n.position },
      retryPolicy: { ...n.retryPolicy },
      config: { ...n.config },
    })),
    edges: draft.edges.map((e) => ({ ...e })),
  };
}

function createInitialDraft(): DesignerDraft {
  return {
    name: "",
    goal: "",
    dependsOnWorkflowId: null,
    autoTriggerOnDependency: false,
    nodes: [],
    edges: [],
  };
}

function nextNodeId(nodes: DesignerNode[]): string {
  let maxIdx = 0;
  for (const n of nodes) {
    const match = /^node-(\d+)$/.exec(n.id);
    if (match) {
      maxIdx = Math.max(maxIdx, Number(match[1]));
    }
  }
  return `node-${maxIdx + 1}`;
}

function nextTaskKey(nodes: DesignerNode[], type: DesignerTaskType): string {
  const prefix = type.toLowerCase().replace("_", "-");
  const existing = new Set(nodes.map((n) => n.taskKey));
  let idx = 1;
  while (existing.has(`${prefix}-${idx}`)) {
    idx++;
  }
  return `${prefix}-${idx}`;
}

function defaultNameForType(type: DesignerTaskType): string {
  switch (type) {
    case "HTTP_CALL":
      return "HTTP Request";
    case "GOOGLE_CONNECTOR":
      return "Google Operation";
    case "HUMAN_WAIT":
      return "Human Approval";
    case "TRANSFORM":
      return "Transform Payload";
    case "ECHO":
      return "Echo Step";
    case "SIMULATED":
      return "Simulated Task";
    case "NOOP":
      return "No-Op Gate";
    case "IF_ELSE":
      return "IF / ELSE Branch";
    case "SWITCH":
      return "Switch Router";
    case "MERGE":
      return "Merge Branches";
    case "LOOP":
      return "Bounded Loop";
    case "WAIT":
      return "Durable Wait";
    case "CALL_WORKFLOW":
      return "Call Workflow";
    case "DATA_MAP":
      return "Data Map";
    case "CSV_PARSE":
      return "CSV Parse";
    case "HTML_EXTRACT":
      return "HTML Extract";
  }
}

export interface AddEdgeResult {
  added: boolean;
  reason?: string;
}

interface DesignerState {
  draft: DesignerDraft;
  past: DesignerDraft[];
  future: DesignerDraft[];
  selectedNodeId: string | null;
  selectedEdgeId: string | null;
  dirty: boolean;
  createdWorkflowId: number | null;
  workflowId: number | null;
  savedVersion: number | null;
  loadedVersion: number | null;

  setDraftMeta: (patch: { name?: string; goal?: string; dependsOnWorkflowId?: number | null; autoTriggerOnDependency?: boolean | null }) => void;
  addNode: (
    type: DesignerTaskType,
    position?: { x: number; y: number },
  ) => string;
  updateNode: (
    id: string,
    patch: Partial<Omit<DesignerNode, "id" | "position">>,
  ) => void;
  setNodePositions: (
    updates: Array<{ id: string; position: { x: number; y: number } }>,
    recordHistory?: boolean,
  ) => void;
  beginDragHistory: () => void;
  removeNode: (id: string) => void;
  addEdge: (source: string, target: string) => AddEdgeResult;
  removeEdge: (id: string) => void;
  selectNode: (id: string | null) => void;
  selectEdge: (id: string | null) => void;
  clearSelection: () => void;
  undo: () => void;
  redo: () => void;
  resetDraft: () => void;
  markCreated: (workflowId: number) => void;
  loadWorkflowVersion: (
    workflowId: number,
    detail: WorkflowVersionDetail,
    latestVersion: number,
  ) => void;
  markSavedVersion: (workflowId: number, versionNumber: number) => void;
  importDraft: (draft: DesignerDraft, preserveWorkflowTarget?: boolean) => void;
  toCreateWorkflowPayload: () => CreateWorkflowPayload;
}

function pushHistory(
  past: DesignerDraft[],
  current: DesignerDraft,
): DesignerDraft[] {
  const next = [...past, cloneDraft(current)];
  return next.length > MAX_HISTORY ? next.slice(next.length - MAX_HISTORY) : next;
}

export const useDesignerStore = create<DesignerState>((set, get) => ({
  draft: createInitialDraft(),
  past: [],
  future: [],
  selectedNodeId: null,
  selectedEdgeId: null,
  dirty: false,
  createdWorkflowId: null,
  workflowId: null,
  savedVersion: null,
  loadedVersion: null,

  setDraftMeta: (patch) =>
    set((state) => ({
      past: pushHistory(state.past, state.draft),
      future: [],
      dirty: true,
      createdWorkflowId: null,
      draft: {
        ...state.draft,
        ...patch,
      },
    })),

  addNode: (type, position) => {
    const state = get();
    const id = nextNodeId(state.draft.nodes);
    const taskKey = nextTaskKey(state.draft.nodes, type);
    const count = state.draft.nodes.length;
    const pos = position ?? {
      x: 120 + (count % 4) * 260,
      y: 100 + Math.floor(count / 4) * 150,
    };

    const newNode: DesignerNode = {
      id,
      taskKey,
      name: defaultNameForType(type),
      taskType: type,
      position: pos,
      joinPolicy: "ALL_SUCCESS",
      timeoutMs: 30_000,
      maxRetries: 2,
      retryPolicy: {
        initialBackoffMs: 500,
        maxBackoffMs: 10_000,
        backoffMultiplier: 2,
        jitter: true,
      },
      config:
        type === "HTTP_CALL"
          ? { method: "GET", url: "", headersJson: "", bodyText: "" }
          : type === "GOOGLE_CONNECTOR"
            ? { connectionId: "", operation: "", parametersJson: "" }
          : type === "HUMAN_WAIT"
            ? {
                waitType: "APPROVAL",
                prompt: "Approve workflow step",
                expectedSignalName: "",
                timeoutSeconds: "",
              }
            : { rawConfigJson: "" },
      whenJson: "",
    };

    set({
      past: pushHistory(state.past, state.draft),
      future: [],
      dirty: true,
      createdWorkflowId: null,
      selectedNodeId: id,
      selectedEdgeId: null,
      draft: {
        ...state.draft,
        nodes: [...state.draft.nodes, newNode],
      },
    });
    return id;
  },

  updateNode: (id, patch) =>
    set((state) => {
      const exists = state.draft.nodes.some((n) => n.id === id);
      if (!exists) return state;
      return {
        past: pushHistory(state.past, state.draft),
        future: [],
        dirty: true,
        createdWorkflowId: null,
        draft: {
          ...state.draft,
          nodes: state.draft.nodes.map((n) =>
            n.id === id
              ? {
                  ...n,
                  ...patch,
                  config: patch.config ? { ...n.config, ...patch.config } : n.config,
                  retryPolicy: patch.retryPolicy
                    ? { ...n.retryPolicy, ...patch.retryPolicy }
                    : n.retryPolicy,
                }
              : n,
          ),
        },
      };
    }),

  setNodePositions: (updates, recordHistory = false) =>
    set((state) => {
      const posMap = new Map(updates.map((u) => [u.id, u.position]));
      const nextNodes = state.draft.nodes.map((n) => {
        const nextPos = posMap.get(n.id);
        return nextPos ? { ...n, position: { ...nextPos } } : n;
      });
      return {
        past: recordHistory ? pushHistory(state.past, state.draft) : state.past,
        future: recordHistory ? [] : state.future,
        dirty: true,
        draft: {
          ...state.draft,
          nodes: nextNodes,
        },
      };
    }),

  beginDragHistory: () =>
    set((state) => ({
      past: pushHistory(state.past, state.draft),
      future: [],
    })),

  removeNode: (id) =>
    set((state) => {
      if (!state.draft.nodes.some((n) => n.id === id)) return state;
      return {
        past: pushHistory(state.past, state.draft),
        future: [],
        dirty: true,
        createdWorkflowId: null,
        selectedNodeId:
          state.selectedNodeId === id ? null : state.selectedNodeId,
        selectedEdgeId: null,
        draft: {
          ...state.draft,
          nodes: state.draft.nodes.filter((n) => n.id !== id),
          edges: state.draft.edges.filter(
            (e) => e.source !== id && e.target !== id,
          ),
        },
      };
    }),

  addEdge: (source, target) => {
    const state = get();
    if (source === target) {
      return { added: false, reason: "Self-connections are not allowed." };
    }
    const exists = state.draft.edges.some(
      (e) => e.source === source && e.target === target,
    );
    if (exists) {
      return { added: false, reason: "Connection already exists." };
    }
    if (wouldCreateCycle(state.draft.nodes, state.draft.edges, source, target)) {
      return {
        added: false,
        reason: "Connection rejected: would create a cycle in the DAG.",
      };
    }

    const edge: DesignerEdge = {
      id: `edge-${source}__${target}`,
      source,
      target,
    };
    set({
      past: pushHistory(state.past, state.draft),
      future: [],
      dirty: true,
      createdWorkflowId: null,
      selectedEdgeId: edge.id,
      selectedNodeId: null,
      draft: {
        ...state.draft,
        edges: [...state.draft.edges, edge],
      },
    });
    return { added: true };
  },

  removeEdge: (id) =>
    set((state) => {
      if (!state.draft.edges.some((e) => e.id === id)) return state;
      return {
        past: pushHistory(state.past, state.draft),
        future: [],
        dirty: true,
        createdWorkflowId: null,
        selectedEdgeId:
          state.selectedEdgeId === id ? null : state.selectedEdgeId,
        draft: {
          ...state.draft,
          edges: state.draft.edges.filter((e) => e.id !== id),
        },
      };
    }),

  selectNode: (id) => set({ selectedNodeId: id, selectedEdgeId: null }),
  selectEdge: (id) => set({ selectedEdgeId: id, selectedNodeId: null }),
  clearSelection: () => set({ selectedNodeId: null, selectedEdgeId: null }),

  undo: () =>
    set((state) => {
      if (state.past.length === 0) return state;
      const previous = state.past[state.past.length - 1];
      return {
        draft: cloneDraft(previous),
        past: state.past.slice(0, -1),
        future: [cloneDraft(state.draft), ...state.future].slice(0, MAX_HISTORY),
        selectedNodeId: null,
        selectedEdgeId: null,
        dirty: true,
      };
    }),

  redo: () =>
    set((state) => {
      if (state.future.length === 0) return state;
      const next = state.future[0];
      return {
        draft: cloneDraft(next),
        past: pushHistory(state.past, state.draft),
        future: state.future.slice(1),
        selectedNodeId: null,
        selectedEdgeId: null,
        dirty: true,
      };
    }),

  resetDraft: () =>
    set({
      draft: createInitialDraft(),
      past: [],
      future: [],
      selectedNodeId: null,
      selectedEdgeId: null,
      dirty: false,
      createdWorkflowId: null,
      workflowId: null,
      savedVersion: null,
      loadedVersion: null,
    }),

  markCreated: (workflowId) =>
    set({
      dirty: false,
      createdWorkflowId: workflowId,
      workflowId,
      savedVersion: 1,
      loadedVersion: 1,
    }),

  loadWorkflowVersion: (workflowId, detail, latestVersion) =>
    set({
      draft: cloneDraft(workflowVersionToDesignerDraft(detail)),
      past: [],
      future: [],
      selectedNodeId: null,
      selectedEdgeId: null,
      dirty: detail.versionNumber !== latestVersion,
      createdWorkflowId: null,
      workflowId,
      savedVersion: latestVersion,
      loadedVersion: detail.versionNumber,
    }),

  markSavedVersion: (workflowId, versionNumber) =>
    set({
      dirty: false,
      createdWorkflowId: null,
      workflowId,
      savedVersion: versionNumber,
      loadedVersion: versionNumber,
    }),

  importDraft: (imported, preserveWorkflowTarget = false) =>
    set((state) => ({
      draft: cloneDraft(imported),
      past: preserveWorkflowTarget ? pushHistory(state.past, state.draft) : [],
      future: [],
      selectedNodeId: null,
      selectedEdgeId: null,
      dirty: true,
      createdWorkflowId: null,
      workflowId: preserveWorkflowTarget ? state.workflowId : null,
      savedVersion: preserveWorkflowTarget ? state.savedVersion : null,
      loadedVersion: preserveWorkflowTarget ? state.loadedVersion : null,
    })),

  toCreateWorkflowPayload: () => {
    const { draft } = get();
    const keyById = new Map(draft.nodes.map((n) => [n.id, n.taskKey.trim()]));

    const tasks: CreateWorkflowTaskPayload[] = draft.nodes.map((node) => {
      const dependsOn = draft.edges
        .filter((e) => e.target === node.id)
        .map((e) => keyById.get(e.source))
        .filter((k): k is string => Boolean(k));

      let config: Record<string, unknown> | undefined;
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
        config = httpCfg;
      } else if (node.taskType === "HUMAN_WAIT") {
        const waitType = node.config.waitType ?? "APPROVAL";
        const hwCfg: Record<string, unknown> = {
          waitType,
          prompt: node.config.prompt?.trim() ?? "",
        };
        if (waitType === "SIGNAL" && node.config.expectedSignalName?.trim()) {
          hwCfg.expectedSignalName = node.config.expectedSignalName.trim();
        }
        if (node.config.timeoutSeconds?.trim()) {
          const sec = Number(node.config.timeoutSeconds.trim());
          if (Number.isInteger(sec)) {
            hwCfg.timeoutSeconds = sec;
          }
        }
        config = hwCfg;
      } else {
        const parsed = tryParseJsonObject(node.config.rawConfigJson);
        if (parsed.ok && parsed.value) {
          config = parsed.value;
        }
      }

      const whenParsed = tryParseJsonObject(node.whenJson);
      const when =
        whenParsed.ok && whenParsed.value ? whenParsed.value : undefined;

      return {
        taskKey: node.taskKey.trim(),
        name: node.name.trim(),
        taskType: node.taskType,
        dependsOn,
        ...(config ? { config } : {}),
        ...(when ? { when } : {}),
        joinPolicy: node.joinPolicy,
        ...(node.priority ? { priority: node.priority } : {}),
        timeoutMs: node.timeoutMs,
        maxRetries: node.maxRetries,
        retryPolicy: node.retryPolicy,
        ...(node.agentKey && node.agentKey.trim() !== ""
          ? { agentKey: node.agentKey.trim() }
          : {}),
      };
    });

    return {
      name: draft.name.trim(),
      goal: draft.goal.trim(),
      ...(draft.dependsOnWorkflowId != null && draft.dependsOnWorkflowId > 0
        ? {
            dependsOnWorkflowId: draft.dependsOnWorkflowId,
            autoTriggerOnDependency: draft.autoTriggerOnDependency === true,
          }
        : {}),
      tasks,
    };
  },
}));
