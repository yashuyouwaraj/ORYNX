"use client";

import "@xyflow/react/dist/style.css";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Drawer from "@mui/material/Drawer";
import IconButton from "@mui/material/IconButton";
import Tooltip from "@mui/material/Tooltip";
import {
  Background,
  BackgroundVariant,
  Controls,
  MarkerType,
  MiniMap,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
  type Connection,
  type Edge,
  type NodeTypes,
  type OnNodesChange,
} from "@xyflow/react";
import {
  CalendarClock,
  CheckCircle2,
  ClipboardList,
  Download,
  ExternalLink,
  History,
  Link2,
  Maximize2,
  PanelLeft,
  PanelRight,
  Play,
  Plus,
  Redo2,
  RefreshCw,
  RotateCcw,
  Save,
  SlidersHorizontal,
  Undo2,
  Upload,
  Webhook,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import {
  useCallback,
  useEffect,
  useMemo,
  useState,
  type DragEvent,
} from "react";

import NodeInspector from "@/components/designer/NodeInspector";
import NodePalette from "@/components/designer/NodePalette";
import TriggerConfigurationPanel from "@/components/designer/TriggerConfigurationPanel";
import ChainConfigurationPanel from "@/components/designer/ChainConfigurationPanel";
import TaskNode, { type TaskFlowNode } from "@/components/designer/TaskNode";
import { GlassIcons, SpotlightCard } from "@/components/reactbits";
import AppShell from "@/components/shell/AppShell";
import { ErrorState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { getActiveAuthToken, getStoredAuthToken } from "@/lib/auth/session";
import {
  exportWorkflowDraftToJson,
  parseAndValidateWorkflowImportJson,
  resolveScopedExecution,
  type ScopedWorkflowExecution,
} from "@/lib/designer/serialization";
import { useDesignerStore } from "@/lib/designer/store";
import type {
  DesignerTaskType,
  WorkflowTriggerMode,
} from "@/lib/designer/types";
import { validateDesignerDraft } from "@/lib/designer/validation";
import { summarizeWorkflowSetup } from "@/lib/designer/setupStatus";
import {
  createWorkflow,
  getAgentsPage,
  getCapabilitiesPage,
  getMyOrganizations,
  getWorkflowById,
  getWorkflowExecutionsPage,
  getWorkflowVersion,
  getWorkflowVersions,
  startWorkflowExecution,
  updateWorkflow,
} from "@/services/api";
import type { Agent } from "@/types/agent";
import type { Capability } from "@/types/capability";
import type { MyEnterpriseOrg } from "@/types/enterprise";
import type { WorkflowVersionSummary } from "@/types/workflow";
import type { WorkflowTriggerSummary } from "@/types/trigger";
import {
  formatOrgErrorMessage,
  resolveOrgSelectionState,
  validateOrgSelectionForCreate,
} from "@/utils/orgSelectionHelpers";

const nodeTypes: NodeTypes = {
  taskNode: TaskNode,
};

const DEFAULT_TRIGGER_SUMMARY: WorkflowTriggerSummary = {
  mode: "MANUAL",
  configuredCount: 0,
  activeCount: 0,
  partiallyLoaded: false,
  label: "Manual start",
};

function WorkflowDesignerInner() {
  const { fitView, zoomIn, zoomOut, screenToFlowPosition } = useReactFlow();
  const searchParams = useSearchParams();
  const queryWorkflowId = searchParams.get("workflowId");
  const queryVersion = searchParams.get("version");

  const draft = useDesignerStore((s) => s.draft);
  const past = useDesignerStore((s) => s.past);
  const future = useDesignerStore((s) => s.future);
  const selectedNodeId = useDesignerStore((s) => s.selectedNodeId);
  const selectedEdgeId = useDesignerStore((s) => s.selectedEdgeId);
  const dirty = useDesignerStore((s) => s.dirty);
  const createdWorkflowId = useDesignerStore((s) => s.createdWorkflowId);
  const workflowId = useDesignerStore((s) => s.workflowId);
  const savedVersion = useDesignerStore((s) => s.savedVersion);
  const loadedVersion = useDesignerStore((s) => s.loadedVersion);

  const setDraftMeta = useDesignerStore((s) => s.setDraftMeta);
  const addNode = useDesignerStore((s) => s.addNode);
  const updateNode = useDesignerStore((s) => s.updateNode);
  const setNodePositions = useDesignerStore((s) => s.setNodePositions);
  const beginDragHistory = useDesignerStore((s) => s.beginDragHistory);
  const removeNode = useDesignerStore((s) => s.removeNode);
  const addEdge = useDesignerStore((s) => s.addEdge);
  const removeEdge = useDesignerStore((s) => s.removeEdge);
  const selectNode = useDesignerStore((s) => s.selectNode);
  const selectEdge = useDesignerStore((s) => s.selectEdge);
  const clearSelection = useDesignerStore((s) => s.clearSelection);
  const undo = useDesignerStore((s) => s.undo);
  const redo = useDesignerStore((s) => s.redo);
  const resetDraft = useDesignerStore((s) => s.resetDraft);
  const markCreated = useDesignerStore((s) => s.markCreated);
  const loadWorkflowVersion = useDesignerStore((s) => s.loadWorkflowVersion);
  const markSavedVersion = useDesignerStore((s) => s.markSavedVersion);
  const importDraft = useDesignerStore((s) => s.importDraft);
  const toCreateWorkflowPayload = useDesignerStore(
    (s) => s.toCreateWorkflowPayload,
  );

  const [paletteDrawerOpen, setPaletteDrawerOpen] = useState(false);
  const [inspectorDrawerOpen, setInspectorDrawerOpen] = useState(false);
  const [resetConfirmOpen, setResetConfirmOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [importText, setImportText] = useState("");
  const [importError, setImportError] = useState<string | null>(null);
  const [importAsNew, setImportAsNew] = useState(true);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [submitAttempted, setSubmitAttempted] = useState(false);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [savedNotice, setSavedNotice] = useState<string | null>(null);
  const [versions, setVersions] = useState<WorkflowVersionSummary[]>([]);
  const [capabilities, setCapabilities] = useState<Capability[]>([]);
  const [capabilitiesLoaded, setCapabilitiesLoaded] = useState(false);
  const [agents, setAgents] = useState<Agent[]>([]);
  const [agentsLoading, setAgentsLoading] = useState(false);
  const [agentsError, setAgentsError] = useState<string | null>(null);
  const [loadingWorkflow, setLoadingWorkflow] = useState(false);
  const [saving, setSaving] = useState(false);
  const [triggerMode, setTriggerMode] = useState<WorkflowTriggerMode>("MANUAL");
  const [triggerPanelOpen, setTriggerPanelOpen] = useState(false);
  const [chainPanelOpen, setChainPanelOpen] = useState(false);
  const [triggerDirty, setTriggerDirty] = useState(false);
  const [triggerSummaryState, setTriggerSummaryState] = useState<{
    workflowId: number | null;
    summary: WorkflowTriggerSummary;
  }>({ workflowId: null, summary: DEFAULT_TRIGGER_SUMMARY });
  // The summary belongs to the workflow it was loaded for; a workflow switch
  // falls back to "no triggers" until the new configuration arrives.
  const triggerSummary =
    triggerSummaryState.workflowId === workflowId ? triggerSummaryState.summary : DEFAULT_TRIGGER_SUMMARY;
  const handleTriggerSummaryChange = useCallback((summary: WorkflowTriggerSummary) => {
    setTriggerSummaryState({ workflowId, summary });
  }, [workflowId]);
  const [runningWorkflow, setRunningWorkflow] = useState(false);
  const [scopedExecution, setScopedExecution] =
    useState<ScopedWorkflowExecution | null>(null);
  const latestExecution = resolveScopedExecution(scopedExecution, workflowId);
  const [myOrgs, setMyOrgs] = useState<MyEnterpriseOrg[]>([]);
  const [selectedOrgKey, setSelectedOrgKey] = useState("");
  const [orgsLoading, setOrgsLoading] = useState(false);
  const [orgsError, setOrgsError] = useState<string | null>(null);

  const readToken = () => getActiveAuthToken(getStoredAuthToken()) ?? undefined;

  useEffect(() => {
    const token = readToken();
    if (!token || workflowId !== null) return;
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (cancelled) return;
      setOrgsLoading(true);
      setOrgsError(null);
      return getMyOrganizations(token)
        .then((orgs) => {
          if (cancelled) return;
          setMyOrgs(orgs);
          const state = resolveOrgSelectionState(orgs, "");
          setSelectedOrgKey((prev) =>
            resolveOrgSelectionState(orgs, prev).selectedOrgKey || state.selectedOrgKey,
          );
        })
        .catch((err) => {
          if (cancelled) return;
          setMyOrgs([]);
          setOrgsError(
            err instanceof Error ? err.message : "Failed to load organizations.",
          );
        })
        .finally(() => {
          if (!cancelled) setOrgsLoading(false);
        });
    });
    return () => {
      cancelled = true;
    };
  }, [workflowId]);

  const loadExistingWorkflow = useCallback(
    async (targetId: number, targetVersion?: number) => {
      const token = readToken();
      if (!token) {
        setFeedbackError(
          "Authentication required: sign in with a valid Bearer JWT to load an existing workflow.",
        );
        return;
      }
      setLoadingWorkflow(true);
      setFeedbackError(null);
      setConflictDetected(false);
      setSavedNotice(null);
      try {
        const [wf, vers] = await Promise.all([
          getWorkflowById(targetId, token),
          getWorkflowVersions(targetId, token),
        ]);
        const latestVer = wf.currentVersion ?? vers[0]?.versionNumber ?? 1;
        const verToLoad = targetVersion ?? latestVer;
        const detail = await getWorkflowVersion(targetId, verToLoad, token);
        setVersions(vers);
        loadWorkflowVersion(targetId, detail, latestVer);
      } catch (err) {
        setFeedbackError(
          err instanceof Error
            ? err.message
            : `Failed to load workflow #${targetId}.`,
        );
      } finally {
        setLoadingWorkflow(false);
      }
    },
    [loadWorkflowVersion],
  );

  useEffect(() => {
    if (!queryWorkflowId) return;
    const parsedId = Number(queryWorkflowId);
    if (!Number.isFinite(parsedId) || parsedId <= 0) return;
    const parsedVer = queryVersion ? Number(queryVersion) : undefined;
    const timer = window.setTimeout(() => {
      void loadExistingWorkflow(
        parsedId,
        parsedVer && Number.isFinite(parsedVer) ? parsedVer : undefined,
      );
    }, 0);
    return () => window.clearTimeout(timer);
  }, [queryWorkflowId, queryVersion, loadExistingWorkflow]);

  useEffect(() => {
    const token = readToken();
    if (!token) return;
    let active = true;
    getCapabilitiesPage({ page: 0, size: 100 }, token)
      .then((res) => {
        if (!active) return;
        setCapabilities(res.content);
        setCapabilitiesLoaded(true);
      })
      .catch(() => {
        // Degrade gracefully when Capability Registry is unreachable
      });

    void Promise.resolve()
      .then(() => {
        if (!active) return null;
        setAgentsLoading(true);
        setAgentsError(null);
        return getAgentsPage({ page: 0, size: 100 }, token);
      })
      .then((res) => {
        if (!active || !res) return;
        setAgents(res.content);
      })
      .catch((err) => {
        if (!active) return;
        setAgentsError(
          err instanceof Error ? err.message : "Failed to load agents",
        );
      })
      .finally(() => {
        if (active) setAgentsLoading(false);
      });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    if (workflowId === null) {
      return;
    }
    const token = readToken();
    if (!token) return;
    let active = true;
    getWorkflowExecutionsPage(workflowId, token, 0, 1)
      .then((res) => {
        if (!active) return;
        const first = res.content[0] ?? null;
        setScopedExecution(first ? { workflowId, execution: first } : null);
      })
      .catch(() => {
        // Non-fatal: execution history badge degrades silently
      });
    return () => {
      active = false;
    };
  }, [workflowId]);

  const validation = useMemo(
    () =>
      validateDesignerDraft(
        draft,
        capabilitiesLoaded ? { capabilities } : undefined,
      ),
    [draft, capabilities, capabilitiesLoaded],
  );

  const flowNodes = useMemo<TaskFlowNode[]>(() => {
    const incomingSet = new Set(draft.edges.map((e) => e.target));
    return draft.nodes.map((node) => {
      const nodeIssues = validation.issues.filter((i) => i.nodeId === node.id);
      const errorCount = nodeIssues.filter((i) => i.severity === "error").length;
      const warningCount = nodeIssues.filter(
        (i) => i.severity === "warning",
      ).length;
      return {
        id: node.id,
        type: "taskNode",
        position: node.position,
        selected: node.id === selectedNodeId,
        data: {
          node,
          errorCount,
          warningCount,
          isRoot: !incomingSet.has(node.id),
        },
      };
    });
  }, [draft.nodes, draft.edges, validation.issues, selectedNodeId]);

  const flowEdges = useMemo<Edge[]>(() => {
    return draft.edges.map((edge) => {
      const isSelected = edge.id === selectedEdgeId;
      return {
        id: edge.id,
        source: edge.source,
        target: edge.target,
        selected: isSelected,
        animated: false,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: isSelected ? "#FFA94D" : "#52525B",
          width: 16,
          height: 16,
        },
        style: {
          stroke: isSelected ? "#FFA94D" : "#3F3F46",
          strokeWidth: isSelected ? 2 : 1.5,
        },
      };
    });
  }, [draft.edges, selectedEdgeId]);

  const selectedNode = useMemo(
    () => draft.nodes.find((n) => n.id === selectedNodeId) ?? null,
    [draft.nodes, selectedNodeId],
  );
  const selectedEdge = useMemo(
    () => draft.edges.find((e) => e.id === selectedEdgeId) ?? null,
    [draft.edges, selectedEdgeId],
  );

  // Designer Keyboard Shortcuts (Undo/Redo/Delete/Escape)
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const isInput =
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.tagName === "SELECT" ||
          target.isContentEditable);
      if (isInput) return;

      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "z") {
        e.preventDefault();
        if (e.shiftKey) {
          redo();
        } else {
          undo();
        }
        return;
      }
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "y") {
        e.preventDefault();
        redo();
        return;
      }
      if (e.key === "Delete" || e.key === "Backspace") {
        if (selectedNodeId) {
          e.preventDefault();
          removeNode(selectedNodeId);
        } else if (selectedEdgeId) {
          e.preventDefault();
          removeEdge(selectedEdgeId);
        }
        return;
      }
      if (e.key === "Escape") {
        clearSelection();
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [
    undo,
    redo,
    selectedNodeId,
    selectedEdgeId,
    removeNode,
    removeEdge,
    clearSelection,
  ]);

  const onNodesChange = useCallback<OnNodesChange<TaskFlowNode>>(
    (changes) => {
      const posUpdates: Array<{
        id: string;
        position: { x: number; y: number };
      }> = [];
      for (const change of changes) {
        if (change.type === "position" && change.position) {
          posUpdates.push({ id: change.id, position: change.position });
        }
      }
      if (posUpdates.length > 0) {
        setNodePositions(posUpdates, false);
      }
    },
    [setNodePositions],
  );

  const onConnect = useCallback(
    (connection: Connection) => {
      if (!connection.source || !connection.target) return;
      const result = addEdge(connection.source, connection.target);
      if (!result.added && result.reason) {
        setFeedbackError(result.reason);
      } else {
        setFeedbackError(null);
      }
    },
    [addEdge],
  );

  const onDragOver = useCallback((event: DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    event.dataTransfer.dropEffect = "move";
  }, []);

  const onDrop = useCallback(
    (event: DragEvent<HTMLDivElement>) => {
      event.preventDefault();
      const type = event.dataTransfer.getData(
        "application/orynx-task-type",
      ) as DesignerTaskType | "";
      if (!type) return;
      const position = screenToFlowPosition({
        x: event.clientX,
        y: event.clientY,
      });
      addNode(type, position);
      setFeedbackError(null);
    },
    [screenToFlowPosition, addNode],
  );

  const handleSaveWorkflow = async () => {
    if (!validation.valid) {
      setSubmitAttempted(true);
      const setup = summarizeWorkflowSetup(draft, validation);
      const missing: string[] = [];
      if (!setup.hasName) missing.push("workflow name");
      if (!setup.hasGoal) missing.push("workflow goal");
      if (!setup.hasTask) missing.push("first task node");
      if (typeof window !== "undefined") {
        if (window.innerWidth < 1024) {
          setInspectorDrawerOpen(true);
        }
        window.setTimeout(() => {
          const targetId =
            setup.firstInvalidTarget === "name"
              ? "designer-workflow-name"
              : setup.firstInvalidTarget === "goal"
                ? "designer-workflow-goal"
                : null;
          if (targetId) {
            const el = document.getElementById(targetId);
            el?.scrollIntoView({ behavior: "smooth", block: "center" });
            el?.focus();
          }
        }, 60);
      }
      setFeedbackError(
        missing.length > 0
          ? `Fill in these first to create your workflow: ${missing.join(", ")}.`
          : setup.summaryLabel,
      );
      return;
    }
    setSubmitAttempted(false);
    const token = readToken();

    if (!token) {
      setFeedbackError(
        "Authentication required: sign in with a valid Bearer JWT before submitting to /api/v1/workflows.",
      );
      return;
    }

    setSaving(true);
    setFeedbackError(null);
    setConflictDetected(false);
    setSavedNotice(null);
    try {
      const payload = toCreateWorkflowPayload();
      if (workflowId !== null && savedVersion !== null) {
        const updated = await updateWorkflow(
          workflowId,
          { ...payload, expectedVersion: savedVersion },
          token,
        );
        markSavedVersion(workflowId, updated.versionNumber);
        const vers = await getWorkflowVersions(workflowId, token);
        setVersions(vers);
        setSavedNotice(
          `Saved workflow #${workflowId} as immutable version v${updated.versionNumber}.`,
        );
      } else {
        const orgErr = validateOrgSelectionForCreate(myOrgs, selectedOrgKey);
        if (orgErr) {
          setFeedbackError(orgErr);
          return;
        }
        const createPayload = selectedOrgKey
          ? { ...payload, orgKey: selectedOrgKey }
          : payload;
        const created = await createWorkflow(createPayload, token);
        markCreated(created.id);
        const vers = await getWorkflowVersions(created.id, token).catch(
          () => [],
        );
        setVersions(vers);
        setSavedNotice(`Created workflow #${created.id} (v1).`);
      }
    } catch (err) {
      const status = (err as { status?: number })?.status;
      if (status === 409) {
        setConflictDetected(true);
        setFeedbackError(
          `Version conflict: workflow #${workflowId} was updated elsewhere (expected v${savedVersion}). Reload the latest version before saving.`,
        );
      } else {
        setFeedbackError(
          formatOrgErrorMessage(
            err,
            "Failed to save workflow on orchestrator-service.",
          ),
        );
      }
    } finally {
      setSaving(false);
    }
  };

  const handleRunWorkflow = async () => {
    if (workflowId === null) {
      setFeedbackError("Save or create the workflow before running it.");
      return;
    }
    const token = readToken();
    if (!token) {
      setFeedbackError(
        "Authentication required: sign in before starting an execution.",
      );
      return;
    }
    setRunningWorkflow(true);
    setFeedbackError(null);
    setSavedNotice(null);
    try {
      const targetVersion = loadedVersion ?? savedVersion ?? undefined;
      const exec = await startWorkflowExecution(workflowId, targetVersion, token);
      setScopedExecution({ workflowId, execution: exec });
      setSavedNotice(
        `Started execution #${exec.id} for workflow #${workflowId} (${exec.status}).`,
      );
    } catch (err) {
      setFeedbackError(
        err instanceof Error
          ? err.message
          : "Failed to start workflow execution.",
      );
    } finally {
      setRunningWorkflow(false);
    }
  };

  const handleExportJson = () => {
    const json = exportWorkflowDraftToJson(draft);
    const blob = new Blob([json], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    const slug =
      draft.name
        .trim()
        .toLowerCase()
        .replace(/[^a-z0-9]+/g, "-")
        .replace(/^-|-$/g, "") || "orynx-workflow";
    a.href = url;
    a.download = `${slug}.orynx.json`;
    a.click();
    URL.revokeObjectURL(url);
  };

  const handleImportSubmit = () => {
    const res = parseAndValidateWorkflowImportJson(importText);
    if (!res.draft) {
      setImportError(res.error ?? "Invalid workflow JSON.");
      return;
    }
    importDraft(res.draft, workflowId !== null && !importAsNew);
    setImportError(null);
    setImportOpen(false);
    setSavedNotice(
      workflowId !== null && !importAsNew
        ? `Imported JSON into working copy of workflow #${workflowId} (unsaved).`
        : "Imported workflow JSON into a new unsaved draft.",
    );
  };

  const inspectorProps = {
    draft,
    selectedNode,
    selectedEdge,
    validation,
    capabilities,
    agents,
    agentsLoading,
    agentsError,
    onUpdateMeta: setDraftMeta,
    onUpdateNode: updateNode,
    onDeleteNode: removeNode,
    onDeleteEdge: removeEdge,
    onSelectNode: (id: string) => {
      selectNode(id);
      setFeedbackError(null);
    },
    onAddFirstNode: () => {
      if (typeof window !== "undefined" && window.innerWidth < 1024) {
        setInspectorDrawerOpen(false);
        setPaletteDrawerOpen(true);
      } else {
        const searchEl = document.querySelector<HTMLInputElement>(
          'aside[aria-label="Task node palette"] input',
        );
        searchEl?.focus();
        searchEl?.scrollIntoView({ behavior: "smooth", block: "center" });
      }
    },
  };

  return (
    <div className="flex h-[calc(100vh-92px)] min-h-[560px] flex-col overflow-hidden rounded-lg border border-[#243656] bg-[#070E1B]">
      {/* Designer Header Toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[#1B2B48] bg-[#0C1628] px-3 py-2">
        <div className="flex min-w-0 items-center gap-2">
          <Tooltip title="Toggle task palette">
            <IconButton
              aria-label="Toggle task palette"
              onClick={() => setPaletteDrawerOpen(true)}
              sx={{ display: { xs: "inline-flex", lg: "none" } }}
            >
              <PanelLeft className="h-4 w-4" />
            </IconButton>
          </Tooltip>

          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h1 className="truncate text-sm font-semibold text-[#F1F5FA]">
                {draft.name.trim() || "Untitled Workflow Draft"}
              </h1>
              {workflowId !== null ? (
                <StatusBadge
                  status={dirty ? "WARNING" : "COMPLETED"}
                  label={
                    dirty
                      ? `#${workflowId} · v${loadedVersion ?? 1} · Unsaved`
                      : `#${workflowId} · v${savedVersion ?? 1}`
                  }
                />
              ) : createdWorkflowId !== null ? (
                <StatusBadge
                  status="COMPLETED"
                  label={`Created #${createdWorkflowId}`}
                />
              ) : (
                <StatusBadge
                  status={dirty ? "WARNING" : "IDLE"}
                  label={dirty ? "Local Draft · Unsaved" : "Local Draft"}
                />
              )}
              {workflowId !== null && versions.length > 0 && (
                <label className="inline-flex items-center gap-1 text-[11px] text-zinc-400">
                  <History className="h-3 w-3" aria-hidden="true" />
                  <select
                    aria-label="Workflow version selector"
                    value={loadedVersion ?? savedVersion ?? 1}
                    disabled={loadingWorkflow}
                    onChange={(e) => {
                      const nextVer = Number(e.target.value);
                      if (Number.isFinite(nextVer)) {
                        void loadExistingWorkflow(workflowId, nextVer);
                      }
                    }}
                    className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[11px] text-[#F1F5FA]"
                  >
                    {versions.map((v) => (
                      <option key={v.id} value={v.versionNumber}>
                        v{v.versionNumber}
                        {v.current ? " (current)" : ""}
                      </option>
                    ))}
                  </select>
                </label>
              )}
              {workflowId !== null && (
                <Link
                  href={`/workflows/${workflowId}`}
                  className="text-[11px] text-[#FFA94D] hover:underline"
                >
                  View Detail
                </Link>
              )}
            </div>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <StatusBadge
            status={
              validation.valid
                ? "HEALTHY"
                : submitAttempted
                  ? "FAILED"
                  : "PENDING"
            }
            label={
              validation.valid
                ? `${draft.nodes.length} nodes · Valid`
                : submitAttempted
                  ? `${validation.errorCount} error${validation.errorCount === 1 ? "" : "s"}`
                  : draft.nodes.length > 0
                    ? `${draft.nodes.length} node${draft.nodes.length === 1 ? "" : "s"} · Draft`
                    : "Draft"
            }
          />

          <div className="mx-1 hidden h-4 w-px bg-white/[0.08] sm:block" />

          <Tooltip title="Undo (Ctrl+Z)">
            <span>
              <IconButton
                aria-label="Undo"
                disabled={past.length === 0}
                onClick={undo}
              >
                <Undo2 className="h-3.5 w-3.5" />
              </IconButton>
            </span>
          </Tooltip>
          <Tooltip title="Redo (Ctrl+Shift+Z)">
            <span>
              <IconButton
                aria-label="Redo"
                disabled={future.length === 0}
                onClick={redo}
              >
                <Redo2 className="h-3.5 w-3.5" />
              </IconButton>
            </span>
          </Tooltip>

          <Tooltip title="Zoom in">
            <IconButton aria-label="Zoom in" onClick={() => void zoomIn()}>
              <ZoomIn className="h-3.5 w-3.5" />
            </IconButton>
          </Tooltip>
          <Tooltip title="Zoom out">
            <IconButton aria-label="Zoom out" onClick={() => void zoomOut()}>
              <ZoomOut className="h-3.5 w-3.5" />
            </IconButton>
          </Tooltip>
          <Tooltip title="Fit DAG to screen">
            <IconButton
              aria-label="Fit to screen"
              onClick={() => void fitView({ padding: 0.2 })}
            >
              <Maximize2 className="h-3.5 w-3.5" />
            </IconButton>
          </Tooltip>

          <Button
            variant="outlined"
            size="small"
            onClick={() => {
              setImportText("");
              setImportError(null);
              setImportOpen(true);
            }}
            startIcon={<Upload className="h-3.5 w-3.5" />}
          >
            Import JSON
          </Button>

          <Button
            variant="outlined"
            size="small"
            disabled={draft.nodes.length === 0}
            onClick={handleExportJson}
            startIcon={<Download className="h-3.5 w-3.5" />}
          >
            Export JSON
          </Button>

          <Button
            variant="outlined"
            size="small"
            onClick={() => setResetConfirmOpen(true)}
            disabled={draft.nodes.length === 0 && !dirty && workflowId === null}
            startIcon={<RotateCcw className="h-3.5 w-3.5" />}
          >
            Reset
          </Button>

          {workflowId === null && myOrgs.length > 0 && (
            <select
              aria-label="Workflow Organization"
              value={selectedOrgKey}
              onChange={(e) => setSelectedOrgKey(e.target.value)}
              disabled={saving || orgsLoading}
              className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              <option value="">
                {orgsLoading ? "Loading orgs..." : "Select org..."}
              </option>
              {myOrgs.map((org) => (
                <option
                  key={org.orgKey}
                  value={org.orgKey}
                  disabled={org.status !== "ACTIVE"}
                >
                  {org.displayName} ({org.orgKey})
                  {org.status !== "ACTIVE" ? " — SUSPENDED" : ""}
                </option>
              ))}
            </select>
          )}
          {workflowId === null && orgsError && (
            <span className="text-[11px] text-[#E4B87A]" title={orgsError}>
              Org load failed
            </span>
          )}

          <Button
            variant="contained"
            size="small"
            disabled={saving || loadingWorkflow}
            onClick={() => void handleSaveWorkflow()}
            startIcon={<Save className="h-3.5 w-3.5" />}
          >
            {saving
              ? "Saving..."
              : workflowId !== null
                ? `Save v${(savedVersion ?? 1) + 1}`
                : "Create Workflow"}
          </Button>

          <Button
            variant="outlined"
            size="small"
            disabled={workflowId === null || saving || runningWorkflow || loadingWorkflow}
            onClick={() => void handleRunWorkflow()}
            startIcon={<Play className="h-3.5 w-3.5 text-[#22C55E]" />}
            title={
              workflowId === null
                ? "Create or load a workflow first to run it"
                : "Start an execution of this workflow"
            }
          >
            {runningWorkflow ? "Starting..." : "Run"}
          </Button>

          <Tooltip title="Toggle inspector">
            <IconButton
              aria-label="Toggle inspector"
              onClick={() => setInspectorDrawerOpen(true)}
              sx={{ display: { xs: "inline-flex", lg: "none" } }}
            >
              <PanelRight className="h-4 w-4" />
            </IconButton>
          </Tooltip>
        </div>
      </div>

      {/* Trigger & Execution Flow Strip */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[#1B2B48] bg-[#13171C] px-3 py-1.5 text-[11px]">
        <div className="flex flex-wrap items-center gap-1.5">
          <span className="font-mono uppercase tracking-wider text-zinc-500">
            Trigger
          </span>
          {(
            [
              { id: "MANUAL", label: "Manual", icon: Play },
              { id: "SCHEDULE", label: "Cron Schedule", icon: CalendarClock },
              { id: "WEBHOOK", label: "Inbound Webhook", icon: Webhook },
              { id: "FORM", label: "Form Submission", icon: ClipboardList },
            ] as const
          ).map((opt) => {
            const Icon = opt.icon;
            const selected = triggerMode === opt.id;
            return (
              <button
                key={opt.id}
                type="button"
                onClick={() => {
                  setTriggerPanelOpen(true);
                  if (triggerDirty && triggerMode !== opt.id) {
                    // Switching trigger type with unsaved changes is blocked by the
                    // panel's own confirmation flow; say so instead of silently
                    // keeping the previous mode.
                    setFeedbackError(
                      "Unsaved trigger changes: save or discard them in the trigger panel before switching trigger type.",
                    );
                    return;
                  }
                  setTriggerMode(opt.id);
                }}
                aria-pressed={selected}
                aria-label={`Configure ${opt.label} trigger`}
                className={`inline-flex cursor-pointer items-center gap-1 rounded px-2 py-0.5 font-medium transition-colors ${
                  selected
                    ? "border border-[#F59E3F]/50 bg-[#F59E3F]/15 text-[#FBD09B]"
                    : "border border-[#243656] bg-[#0C1628] text-zinc-400 hover:text-zinc-200"
                }`}
              >
                <Icon className="h-3 w-3" aria-hidden="true" />
                <span>{opt.label}</span>
              </button>
            );
          })}

          <button
            type="button"
            onClick={() => setTriggerPanelOpen(true)}
            className="ml-1 inline-flex items-center gap-1 rounded border border-[#344D78] bg-[#12203A] px-2 py-1 text-[11px] font-medium text-[#F1F5FA] hover:border-[#F59E3F]"
          >
            <SlidersHorizontal className="h-3 w-3 text-[#F7B267]" aria-hidden="true" />
            {triggerSummary.label}
          </button>

          {triggerMode === "SCHEDULE" && (
            <Link
              href="/schedules"
              className="ml-1 inline-flex items-center gap-1 text-[#F7B267] hover:underline"
            >
              Manage Schedules
              <ExternalLink className="h-3 w-3" aria-hidden="true" />
            </Link>
          )}
          {triggerMode === "WEBHOOK" && (
            <Link
              href="/webhooks"
              className="ml-1 inline-flex items-center gap-1 text-[#F7B267] hover:underline"
            >
              Manage Webhooks
              <ExternalLink className="h-3 w-3" aria-hidden="true" />
            </Link>
          )}
          {triggerMode === "FORM" && (
            <Link
              href="/forms"
              className="ml-1 inline-flex items-center gap-1 text-[#F7B267] hover:underline"
            >
              Manage Forms
              <ExternalLink className="h-3 w-3" aria-hidden="true" />
            </Link>
          )}
          <button
            type="button"
            onClick={() => setChainPanelOpen(true)}
            className="ml-2 inline-flex items-center gap-1 rounded border border-[#344D78] bg-[#12203A] px-2 py-1 text-[11px] font-medium text-[#F1F5FA] hover:border-[#F59E3F]"
            title="Configure workflow chain (run after another workflow completes)"
          >
            <Link2 className="h-3 w-3 text-[#F7B267]" aria-hidden="true" />
            Chain
          </button>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {workflowId !== null && latestExecution ? (
            <>
              <span className="text-zinc-500">Latest Run:</span>
              <StatusBadge
                status={latestExecution.status}
                label={`#${latestExecution.id} · ${latestExecution.status}`}
              />
              {latestExecution.status === "PAUSED" && (
                <Link
                  href="/approvals"
                  className="text-amber-300 hover:underline"
                >
                  Open Approvals
                </Link>
              )}
              <Link
                href={`/workflows/${workflowId}`}
                className="inline-flex items-center gap-1 text-[#F7B267] hover:underline"
              >
                Execution History
                <ExternalLink className="h-3 w-3" aria-hidden="true" />
              </Link>
            </>
          ) : (
            <span className="text-zinc-500">
              {workflowId !== null
                ? "No executions yet — click Run to start"
                : "Save workflow to enable Run, Schedules, Webhooks, or Forms"}
            </span>
          )}
        </div>
      </div>

      {feedbackError && (
        <div className="flex items-center justify-between gap-2 border-b border-[#1B2B48] bg-[#0C1628] px-3 py-2">
          <div className="min-w-0 flex-1">
            <ErrorState
              compact
              title={
                conflictDetected
                  ? "Stale version conflict (409)"
                  : "Designer action blocked"
              }
              message={feedbackError}
            />
          </div>
          {conflictDetected && workflowId !== null && (
            <Button
              variant="outlined"
              size="small"
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              onClick={() => void loadExistingWorkflow(workflowId)}
            >
              Reload Latest
            </Button>
          )}
          <Button
            variant="text"
            size="small"
            onClick={() => {
              setFeedbackError(null);
              setConflictDetected(false);
            }}
          >
            Dismiss
          </Button>
        </div>
      )}

      {(savedNotice || createdWorkflowId !== null) && (
        <div
          role="status"
          className="flex items-center gap-2 border-b border-emerald-500/25 bg-emerald-500/[0.08] px-3.5 py-2 text-xs text-emerald-200"
        >
          <CheckCircle2 className="h-4 w-4 text-emerald-400" />
          <span>
            {savedNotice ??
              `Workflow #${createdWorkflowId} created in orchestrator-service.`}
          </span>
        </div>
      )}

      {/* Main 3-Pane Workspace */}
      <div className="flex min-h-0 flex-1">
        {/* Left Task Palette (Desktop) */}
        <aside
          aria-label="Task node palette"
          className="hidden w-[236px] shrink-0 border-r border-[#1B2B48] lg:block"
        >
          <NodePalette
            onAddNode={(type) => {
              addNode(type);
              setFeedbackError(null);
            }}
          />
        </aside>

        {/* Center Interactive React Flow Canvas */}
        <div
          className="relative min-w-0 flex-1 bg-[#070E1B]"
          onDragOver={onDragOver}
          onDrop={onDrop}
        >
          <ReactFlow
            nodes={flowNodes}
            edges={flowEdges}
            nodeTypes={nodeTypes}
            onNodesChange={onNodesChange}
            onNodeDragStart={() => beginDragHistory()}
            onConnect={onConnect}
            onNodeClick={(_e, node) => {
              selectNode(node.id);
              setFeedbackError(null);
            }}
            onEdgeClick={(_e, edge) => {
              selectEdge(edge.id);
              setFeedbackError(null);
            }}
            onPaneClick={clearSelection}
            deleteKeyCode={null}
            fitView
            proOptions={{ hideAttribution: true }}
            className="orynx-reactflow"
          >
            <Background
              variant={BackgroundVariant.Dots}
              gap={20}
              size={1}
              color="rgba(255,255,255,0.08)"
            />
            <Controls
              showInteractive={false}
              className="!border !border-[#243656] !bg-[#0C1628] !shadow-none [&>button]:!border-[#1B2B48] [&>button]:!bg-[#0C1628] [&>button]:!fill-zinc-300 hover:[&>button]:!bg-[#12203A]"
            />
            <MiniMap
              pannable
              zoomable
              nodeColor="#F59E3F"
              maskColor="rgba(17, 20, 24, 0.72)"
              className="!hidden !border !border-[#243656] !bg-[#0C1628] sm:!block"
            />
          </ReactFlow>

          {/* Empty Canvas Onboarding */}
          {draft.nodes.length === 0 && (
            <div className="pointer-events-none absolute inset-0 flex items-center justify-center p-6">
              <SpotlightCard className="pointer-events-auto max-w-md border-[#243656] bg-[#0C1628]/95 p-6 text-center shadow-2xl">
                <div className="mx-auto mb-3 flex justify-center">
                  <GlassIcons
                    icon={<SlidersHorizontal className="h-4 w-4" aria-hidden="true" />}
                    tone="amber"
                    size="md"
                  />
                </div>
                <h2 className="text-sm font-semibold text-[#F1F5FA]">
                  Start building your workflow DAG
                </h2>
                <p className="mt-1.5 text-xs leading-5 text-[#9FB1CA]">
                  Drag task nodes from the palette or add a starting task below.
                  Connect output handles to target inputs to declare{" "}
                  <span className="font-mono text-[#F1F5FA]">dependsOn</span>{" "}
                  edges.
                </p>
                <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
                  <Button
                    variant="contained"
                    size="small"
                    startIcon={<Plus className="h-3.5 w-3.5" />}
                    onClick={() => addNode("HTTP_CALL", { x: 140, y: 140 })}
                  >
                    Add HTTP Call
                  </Button>
                  <Button
                    variant="outlined"
                    size="small"
                    startIcon={<Plus className="h-3.5 w-3.5" />}
                    onClick={() => addNode("TRANSFORM", { x: 140, y: 140 })}
                  >
                    Add Transform
                  </Button>
                  <Button
                    variant="outlined"
                    size="small"
                    startIcon={<SlidersHorizontal className="h-3.5 w-3.5" />}
                    onClick={() => setTriggerPanelOpen(true)}
                  >
                    Configure Trigger
                  </Button>
                </div>
              </SpotlightCard>
            </div>
          )}
        </div>

        {/* Right Contextual Inspector (Desktop) */}
        <aside
          aria-label="Node and workflow inspector"
          className="hidden w-[330px] shrink-0 border-l border-[#1B2B48] lg:block"
        >
          <NodeInspector {...inspectorProps} />
        </aside>
      </div>

      <TriggerConfigurationPanel
        key={workflowId ?? "new"}
        workflowId={workflowId}
        loadedVersion={loadedVersion}
        open={triggerPanelOpen}
        mode={triggerMode}
        runningWorkflow={runningWorkflow}
        onModeChange={setTriggerMode}
        onOpenChange={setTriggerPanelOpen}
        onSummaryChange={handleTriggerSummaryChange}
        onDirtyChange={setTriggerDirty}
        onRunWorkflow={() => void handleRunWorkflow()}
      />

      <ChainConfigurationPanel
        open={chainPanelOpen}
        onClose={() => setChainPanelOpen(false)}
        currentWorkflowId={workflowId}
        dependsOnWorkflowId={draft.dependsOnWorkflowId ?? null}
        autoTriggerOnDependency={draft.autoTriggerOnDependency === true}
        onChange={(patch) => {
          setDraftMeta(patch);
        }}
      />

      {/* Mobile / Narrow Drawers */}
      <Drawer
        open={paletteDrawerOpen}
        onClose={() => setPaletteDrawerOpen(false)}
        sx={{ "& .MuiDrawer-paper": { width: 264 } }}
      >
        <NodePalette
          onAddNode={(type) => {
            addNode(type);
            setPaletteDrawerOpen(false);
          }}
        />
      </Drawer>

      <Drawer
        anchor="right"
        open={inspectorDrawerOpen}
        onClose={() => setInspectorDrawerOpen(false)}
        sx={{ "& .MuiDrawer-paper": { width: 320 } }}
      >
        <NodeInspector {...inspectorProps} />
      </Drawer>

      {/* Reset Confirmation Dialog */}
      <Dialog
        open={resetConfirmOpen}
        onClose={() => setResetConfirmOpen(false)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="reset-draft-dialog-title"
      >
        <div className="bg-[#0C1628] p-4">
          <h2
            id="reset-draft-dialog-title"
            className="text-sm font-semibold text-[#F1F5FA]"
          >
            Reset local workflow draft?
          </h2>
          <p className="mt-1.5 text-xs leading-5 text-zinc-400">
            This clears all draft nodes, connections, and undo history from the
            canvas.
          </p>
          <div className="mt-4 flex justify-end gap-2">
            <Button
              variant="outlined"
              onClick={() => setResetConfirmOpen(false)}
            >
              Cancel
            </Button>
            <Button
              variant="contained"
              color="error"
              onClick={() => {
                resetDraft();
                setFeedbackError(null);
                setResetConfirmOpen(false);
              }}
            >
              Reset Draft
            </Button>
          </div>
        </div>
      </Dialog>

      {/* Import Workflow JSON Dialog */}
      <Dialog
        open={importOpen}
        onClose={() => setImportOpen(false)}
        maxWidth="sm"
        fullWidth
        aria-labelledby="import-json-dialog-title"
      >
        <div className="bg-[#0C1628] p-4">
          <h2
            id="import-json-dialog-title"
            className="text-sm font-semibold text-[#F1F5FA]"
          >
            Import Workflow JSON
          </h2>
          <p className="mt-1 text-xs text-zinc-400">
            Paste an exported OrynX workflow JSON definition. It is validated
            locally for schema, task types, and DAG acyclicity before loading
            into the designer.
          </p>
          <textarea
            aria-label="Workflow JSON payload"
            rows={10}
            value={importText}
            onChange={(e) => setImportText(e.target.value)}
            placeholder='{"schemaVersion":1,"name":"My Workflow","goal":"...","tasks":[...]}'
            className="mt-3 w-full rounded border border-[#243656] bg-[#070E1B] p-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#FFA94D] focus:outline-none"
          />
          {workflowId !== null && (
            <label className="mt-2 flex items-center gap-2 text-xs text-zinc-300">
              <input
                type="checkbox"
                checked={importAsNew}
                onChange={(e) => setImportAsNew(e.target.checked)}
              />
              <span>
                Import as a new workflow draft (do not overwrite #{workflowId})
              </span>
            </label>
          )}
          {importError && (
            <p className="mt-2 text-xs text-rose-400">{importError}</p>
          )}
          <div className="mt-4 flex justify-end gap-2">
            <Button variant="outlined" onClick={() => setImportOpen(false)}>
              Cancel
            </Button>
            <Button variant="contained" onClick={handleImportSubmit}>
              Load into Designer
            </Button>
          </div>
        </div>
      </Dialog>
    </div>
  );
}

export default function WorkflowDesigner() {
  return (
    <AppShell>
      <ReactFlowProvider>
        <WorkflowDesignerInner />
      </ReactFlowProvider>
    </AppShell>
  );
}
