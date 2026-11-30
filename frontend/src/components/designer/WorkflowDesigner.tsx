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
  CheckCircle2,
  Maximize2,
  PanelLeft,
  PanelRight,
  Plus,
  Redo2,
  RotateCcw,
  Save,
  SlidersHorizontal,
  Undo2,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import {
  useCallback,
  useEffect,
  useMemo,
  useState,
  type DragEvent,
} from "react";

import NodeInspector from "@/components/designer/NodeInspector";
import NodePalette from "@/components/designer/NodePalette";
import TaskNode, { type TaskFlowNode } from "@/components/designer/TaskNode";
import AppShell from "@/components/shell/AppShell";
import { ErrorState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { useDesignerStore } from "@/lib/designer/store";
import type { DesignerTaskType } from "@/lib/designer/types";
import { validateDesignerDraft } from "@/lib/designer/validation";
import { createWorkflow } from "@/services/api";

const nodeTypes: NodeTypes = {
  taskNode: TaskNode,
};

function WorkflowDesignerInner() {
  const { fitView, zoomIn, zoomOut, screenToFlowPosition } = useReactFlow();

  const draft = useDesignerStore((s) => s.draft);
  const past = useDesignerStore((s) => s.past);
  const future = useDesignerStore((s) => s.future);
  const selectedNodeId = useDesignerStore((s) => s.selectedNodeId);
  const selectedEdgeId = useDesignerStore((s) => s.selectedEdgeId);
  const dirty = useDesignerStore((s) => s.dirty);
  const createdWorkflowId = useDesignerStore((s) => s.createdWorkflowId);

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
  const toCreateWorkflowPayload = useDesignerStore(
    (s) => s.toCreateWorkflowPayload,
  );

  const [paletteDrawerOpen, setPaletteDrawerOpen] = useState(false);
  const [inspectorDrawerOpen, setInspectorDrawerOpen] = useState(false);
  const [resetConfirmOpen, setResetConfirmOpen] = useState(false);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  const validation = useMemo(() => validateDesignerDraft(draft), [draft]);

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
          color: isSelected ? "#6E7BF2" : "#52525B",
          width: 16,
          height: 16,
        },
        style: {
          stroke: isSelected ? "#6E7BF2" : "#3F3F46",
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

  const handleCreateWorkflow = async () => {
    if (!validation.valid) {
      setFeedbackError(
        `Fix ${validation.errorCount} validation error(s) before creating workflow.`,
      );
      return;
    }
    const token =
      typeof window !== "undefined"
        ? (localStorage.getItem("orynx_token") ??
          localStorage.getItem("token") ??
          undefined)
        : undefined;

    if (!token) {
      setFeedbackError(
        "Authentication required: sign in with a valid Bearer JWT before submitting to /api/v1/workflows.",
      );
      return;
    }

    setSaving(true);
    setFeedbackError(null);
    try {
      const payload = toCreateWorkflowPayload();
      const created = await createWorkflow(payload, token);
      markCreated(created.id);
    } catch (err) {
      setFeedbackError(
        err instanceof Error
          ? err.message
          : "Failed to create workflow on orchestrator-service.",
      );
    } finally {
      setSaving(false);
    }
  };

  const inspectorProps = {
    draft,
    selectedNode,
    selectedEdge,
    validation,
    onUpdateMeta: setDraftMeta,
    onUpdateNode: updateNode,
    onDeleteNode: removeNode,
    onDeleteEdge: removeEdge,
    onSelectNode: (id: string) => {
      selectNode(id);
      setFeedbackError(null);
    },
  };

  return (
    <div className="flex h-[calc(100vh-92px)] min-h-[560px] flex-col overflow-hidden rounded-lg border border-white/[0.08] bg-[#090A0D]">
      {/* Designer Header Toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-white/[0.06] bg-[#0F1116] px-3 py-2">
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
              <h1 className="truncate text-sm font-semibold text-[#EDEDEF]">
                {draft.name.trim() || "Untitled Workflow Draft"}
              </h1>
              {createdWorkflowId !== null ? (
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
            </div>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <StatusBadge
            status={validation.valid ? "HEALTHY" : "FAILED"}
            label={
              validation.valid
                ? `${draft.nodes.length} nodes · Valid`
                : `${validation.errorCount} error${validation.errorCount === 1 ? "" : "s"}`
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
            onClick={() => setResetConfirmOpen(true)}
            disabled={draft.nodes.length === 0 && !dirty}
            startIcon={<RotateCcw className="h-3.5 w-3.5" />}
          >
            Reset
          </Button>

          <Button
            variant="contained"
            size="small"
            disabled={saving}
            onClick={() => void handleCreateWorkflow()}
            startIcon={<Save className="h-3.5 w-3.5" />}
          >
            {saving ? "Creating..." : "Create Workflow"}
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

      {feedbackError && (
        <div className="flex items-center justify-between gap-2 border-b border-white/[0.06] bg-[#0F1116] px-3 py-2">
          <div className="min-w-0 flex-1">
            <ErrorState
              compact
              title="Designer action blocked"
              message={feedbackError}
            />
          </div>
          <Button
            variant="text"
            size="small"
            onClick={() => setFeedbackError(null)}
          >
            Dismiss
          </Button>
        </div>
      )}

      {createdWorkflowId !== null && (
        <div
          role="status"
          className="flex items-center gap-2 border-b border-emerald-500/25 bg-emerald-500/[0.08] px-3.5 py-2 text-xs text-emerald-200"
        >
          <CheckCircle2 className="h-4 w-4 text-emerald-400" />
          <span>
            Workflow <span className="font-mono">#{createdWorkflowId}</span>{" "}
            created in orchestrator-service.
          </span>
        </div>
      )}

      {/* Main 3-Pane Workspace */}
      <div className="flex min-h-0 flex-1">
        {/* Left Task Palette (Desktop) */}
        <aside
          aria-label="Task node palette"
          className="hidden w-[236px] shrink-0 border-r border-white/[0.06] lg:block"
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
          className="relative min-w-0 flex-1 bg-[#090A0D]"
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
              className="!border !border-white/[0.08] !bg-[#0F1116] !shadow-none [&>button]:!border-white/[0.06] [&>button]:!bg-[#0F1116] [&>button]:!fill-zinc-300 hover:[&>button]:!bg-[#161922]"
            />
            <MiniMap
              pannable
              zoomable
              nodeColor="#5E6AD2"
              maskColor="rgba(9, 10, 13, 0.72)"
              className="!hidden !border !border-white/[0.08] !bg-[#0F1116] sm:!block"
            />
          </ReactFlow>

          {/* Empty Canvas Onboarding */}
          {draft.nodes.length === 0 && (
            <div className="pointer-events-none absolute inset-0 flex items-center justify-center p-6">
              <div className="pointer-events-auto max-w-md rounded-lg border border-white/[0.08] bg-[#0F1116]/95 p-5 text-center">
                <div className="mx-auto mb-2.5 flex h-8 w-8 items-center justify-center rounded-md border border-[#5E6AD2]/35 bg-[#5E6AD2]/15 text-[#6E7BF2]">
                  <SlidersHorizontal className="h-4 w-4" aria-hidden="true" />
                </div>
                <h2 className="text-sm font-semibold text-[#EDEDEF]">
                  Start building your workflow DAG
                </h2>
                <p className="mt-1 text-xs leading-5 text-zinc-400">
                  Drag task nodes from the palette or add a starting task below.
                  Connect output handles to target inputs to declare{" "}
                  <span className="font-mono text-zinc-300">dependsOn</span>{" "}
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
                    startIcon={<Plus className="h-3.5 w-3.5" />}
                    onClick={() => addNode("NOOP", { x: 140, y: 140 })}
                  >
                    Add No-Op
                  </Button>
                </div>
              </div>
            </div>
          )}
        </div>

        {/* Right Contextual Inspector (Desktop) */}
        <aside
          aria-label="Node and workflow inspector"
          className="hidden w-[330px] shrink-0 border-l border-white/[0.06] lg:block"
        >
          <NodeInspector {...inspectorProps} />
        </aside>
      </div>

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
        <div className="bg-[#0F1116] p-4">
          <h2
            id="reset-draft-dialog-title"
            className="text-sm font-semibold text-[#EDEDEF]"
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
