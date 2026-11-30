"use client";

import Button from "@mui/material/Button";
import { AlertCircle, AlertTriangle, Trash2 } from "lucide-react";

import type {
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  DesignerTaskType,
  HttpMethod,
  JoinPolicy,
  ValidationReport,
} from "@/lib/designer/types";
import { StatusBadge } from "@/components/ui/StatusBadge";

export interface NodeInspectorProps {
  draft: DesignerDraft;
  selectedNode: DesignerNode | null;
  selectedEdge: DesignerEdge | null;
  validation: ValidationReport;
  onUpdateMeta: (patch: { name?: string; goal?: string }) => void;
  onUpdateNode: (
    id: string,
    patch: Partial<Omit<DesignerNode, "id" | "position">>,
  ) => void;
  onDeleteNode: (id: string) => void;
  onDeleteEdge: (id: string) => void;
  onSelectNode: (id: string) => void;
}

const TASK_TYPES: DesignerTaskType[] = [
  "HTTP_CALL",
  "TRANSFORM",
  "ECHO",
  "SIMULATED",
  "NOOP",
];

const HTTP_METHODS: HttpMethod[] = ["GET", "POST", "PUT", "PATCH", "DELETE"];

const inputClass =
  "h-8 w-full rounded-md border border-white/[0.09] bg-[#090A0D] px-2.5 text-xs text-[#EDEDEF] placeholder:text-zinc-500 focus:border-[#5E6AD2] focus:outline-none";

const textareaClass =
  "w-full rounded-md border border-white/[0.09] bg-[#090A0D] p-2 font-mono text-[11px] text-[#EDEDEF] placeholder:text-zinc-500 focus:border-[#5E6AD2] focus:outline-none";

export default function NodeInspector({
  draft,
  selectedNode,
  selectedEdge,
  validation,
  onUpdateMeta,
  onUpdateNode,
  onDeleteNode,
  onDeleteEdge,
  onSelectNode,
}: NodeInspectorProps) {
  if (selectedEdge) {
    const sourceNode = draft.nodes.find((n) => n.id === selectedEdge.source);
    const targetNode = draft.nodes.find((n) => n.id === selectedEdge.target);

    return (
      <div className="flex h-full flex-col bg-[#0F1116]">
        <div className="border-b border-white/[0.06] px-3.5 py-2.5">
          <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
            Dependency Edge
          </p>
          <p className="mt-0.5 font-mono text-xs text-[#EDEDEF]">
            {sourceNode?.taskKey ?? selectedEdge.source} &rarr;{" "}
            {targetNode?.taskKey ?? selectedEdge.target}
          </p>
        </div>

        <div className="flex-1 space-y-3 p-3.5 text-xs text-zinc-400">
          <p>
            Target task{" "}
            <span className="font-mono text-zinc-200">
              {targetNode?.taskKey}
            </span>{" "}
            declares{" "}
            <span className="font-mono text-zinc-200">
              {sourceNode?.taskKey}
            </span>{" "}
            in its <span className="font-mono text-zinc-300">dependsOn</span>{" "}
            list.
          </p>

          <Button
            variant="outlined"
            color="error"
            fullWidth
            startIcon={<Trash2 className="h-3.5 w-3.5" />}
            onClick={() => onDeleteEdge(selectedEdge.id)}
            sx={{
              borderColor: "rgba(244, 63, 94, 0.35)",
              color: "#FDA4AF",
              "&:hover": {
                borderColor: "rgba(244, 63, 94, 0.55)",
                backgroundColor: "rgba(244, 63, 94, 0.12)",
              },
            }}
          >
            Delete Connection
          </Button>
        </div>
      </div>
    );
  }

  if (selectedNode) {
    const nodeIssues = validation.issues.filter(
      (i) => i.nodeId === selectedNode.id,
    );

    return (
      <div className="flex h-full flex-col bg-[#0F1116]">
        <div className="flex items-center justify-between border-b border-white/[0.06] px-3.5 py-2.5">
          <div className="min-w-0">
            <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
              Task Inspector
            </p>
            <p className="truncate font-mono text-xs text-cyan-300">
              {selectedNode.taskKey}
            </p>
          </div>
          <Button
            variant="text"
            size="small"
            onClick={() => onDeleteNode(selectedNode.id)}
            aria-label="Delete selected node"
            sx={{ color: "#FDA4AF", minWidth: "auto", px: 1 }}
          >
            <Trash2 className="h-3.5 w-3.5" />
          </Button>
        </div>

        <div className="flex-1 space-y-3.5 overflow-y-auto p-3.5">
          {nodeIssues.length > 0 && (
            <div className="space-y-1.5">
              {nodeIssues.map((issue) => (
                <div
                  key={issue.id}
                  role="alert"
                  className={`flex items-start gap-2 rounded-md border px-2.5 py-2 text-[11px] ${
                    issue.severity === "error"
                      ? "border-rose-500/30 bg-rose-500/10 text-rose-200"
                      : "border-amber-500/30 bg-amber-500/10 text-amber-200"
                  }`}
                >
                  {issue.severity === "error" ? (
                    <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-rose-400" />
                  ) : (
                    <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-400" />
                  )}
                  <span>{issue.message}</span>
                </div>
              ))}
            </div>
          )}

          {/* Identity */}
          <div className="space-y-2.5">
            <div>
              <label
                htmlFor="inspector-node-name"
                className="mb-1 block text-[11px] font-medium text-zinc-400"
              >
                Task Name
              </label>
              <input
                id="inspector-node-name"
                type="text"
                value={selectedNode.name}
                onChange={(e) =>
                  onUpdateNode(selectedNode.id, { name: e.target.value })
                }
                className={inputClass}
              />
            </div>

            <div>
              <label
                htmlFor="inspector-node-key"
                className="mb-1 block text-[11px] font-medium text-zinc-400"
              >
                Task Key (unique ID)
              </label>
              <input
                id="inspector-node-key"
                type="text"
                value={selectedNode.taskKey}
                onChange={(e) =>
                  onUpdateNode(selectedNode.id, { taskKey: e.target.value })
                }
                className={`${inputClass} font-mono`}
              />
            </div>

            <div className="grid grid-cols-2 gap-2">
              <div>
                <label
                  htmlFor="inspector-node-type"
                  className="mb-1 block text-[11px] font-medium text-zinc-400"
                >
                  Task Type
                </label>
                <select
                  id="inspector-node-type"
                  value={selectedNode.taskType}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      taskType: e.target.value as DesignerTaskType,
                    })
                  }
                  className={inputClass}
                >
                  {TASK_TYPES.map((t) => (
                    <option key={t} value={t}>
                      {t}
                    </option>
                  ))}
                </select>
              </div>

              <div>
                <label
                  htmlFor="inspector-join-policy"
                  className="mb-1 block text-[11px] font-medium text-zinc-400"
                >
                  Join Policy
                </label>
                <select
                  id="inspector-join-policy"
                  value={selectedNode.joinPolicy}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      joinPolicy: e.target.value as JoinPolicy,
                    })
                  }
                  className={inputClass}
                >
                  <option value="ALL_SUCCESS">ALL_SUCCESS</option>
                  <option value="ANY_SUCCESS">ANY_SUCCESS</option>
                </select>
              </div>
            </div>
          </div>

          {/* Task Type Configuration */}
          {selectedNode.taskType === "HTTP_CALL" ? (
            <div className="space-y-2.5 border-t border-white/[0.06] pt-3">
              <p className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
                HTTP Call Configuration
              </p>

              <div className="grid grid-cols-[92px_minmax(0,1fr)] gap-2">
                <div>
                  <label
                    htmlFor="inspector-http-method"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Method
                  </label>
                  <select
                    id="inspector-http-method"
                    value={selectedNode.config.method ?? "GET"}
                    onChange={(e) =>
                      onUpdateNode(selectedNode.id, {
                        config: { method: e.target.value as HttpMethod },
                      })
                    }
                    className={inputClass}
                  >
                    {HTTP_METHODS.map((m) => (
                      <option key={m} value={m}>
                        {m}
                      </option>
                    ))}
                  </select>
                </div>

                <div>
                  <label
                    htmlFor="inspector-http-url"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Target URL
                  </label>
                  <input
                    id="inspector-http-url"
                    type="text"
                    placeholder="https://api.example.com/hook"
                    value={selectedNode.config.url ?? ""}
                    onChange={(e) =>
                      onUpdateNode(selectedNode.id, {
                        config: { url: e.target.value },
                      })
                    }
                    className={`${inputClass} font-mono`}
                  />
                </div>
              </div>

              <div>
                <label
                  htmlFor="inspector-http-headers"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Headers JSON (use {"{{secret:NAME}}"} for credentials)
                </label>
                <textarea
                  id="inspector-http-headers"
                  rows={3}
                  placeholder={'{"Authorization": "Bearer {{secret:API_KEY}}"}'}
                  value={selectedNode.config.headersJson ?? ""}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      config: { headersJson: e.target.value },
                    })
                  }
                  className={textareaClass}
                />
              </div>

              <div>
                <label
                  htmlFor="inspector-http-body"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Request Body (optional)
                </label>
                <textarea
                  id="inspector-http-body"
                  rows={3}
                  placeholder='{"event": "triggered"}'
                  value={selectedNode.config.bodyText ?? ""}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      config: { bodyText: e.target.value },
                    })
                  }
                  className={textareaClass}
                />
              </div>
            </div>
          ) : (
            <div className="space-y-2 border-t border-white/[0.06] pt-3">
              <label
                htmlFor="inspector-raw-config"
                className="block text-[11px] font-medium text-zinc-400"
              >
                Task Config JSON (optional)
              </label>
              <textarea
                id="inspector-raw-config"
                rows={4}
                placeholder='{"message": "{{tasks.step1.output.data}}"}'
                value={selectedNode.config.rawConfigJson ?? ""}
                onChange={(e) =>
                  onUpdateNode(selectedNode.id, {
                    config: { rawConfigJson: e.target.value },
                  })
                }
                className={textareaClass}
              />
            </div>
          )}

          {/* Timeout & Retry Policy */}
          <div className="space-y-2.5 border-t border-white/[0.06] pt-3">
            <p className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
              Execution &amp; Retry Policy
            </p>
            <div className="grid grid-cols-2 gap-2">
              <div>
                <label
                  htmlFor="inspector-timeout"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Timeout (ms)
                </label>
                <input
                  id="inspector-timeout"
                  type="number"
                  min={100}
                  max={300000}
                  value={selectedNode.timeoutMs}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      timeoutMs: Number(e.target.value) || 0,
                    })
                  }
                  className={`${inputClass} font-mono tabular-nums`}
                />
              </div>
              <div>
                <label
                  htmlFor="inspector-retries"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Max Retries (0–10)
                </label>
                <input
                  id="inspector-retries"
                  type="number"
                  min={0}
                  max={10}
                  value={selectedNode.maxRetries}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      maxRetries: Math.max(0, Number(e.target.value) || 0),
                    })
                  }
                  className={`${inputClass} font-mono tabular-nums`}
                />
              </div>
            </div>

            <div className="grid grid-cols-2 gap-2">
              <div>
                <label
                  htmlFor="inspector-backoff-initial"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Initial Backoff (ms)
                </label>
                <input
                  id="inspector-backoff-initial"
                  type="number"
                  min={0}
                  max={60000}
                  value={selectedNode.retryPolicy.initialBackoffMs ?? 500}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      retryPolicy: {
                        initialBackoffMs: Number(e.target.value) || 0,
                      },
                    })
                  }
                  className={`${inputClass} font-mono tabular-nums`}
                />
              </div>
              <div>
                <label
                  htmlFor="inspector-backoff-max"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Max Backoff (ms)
                </label>
                <input
                  id="inspector-backoff-max"
                  type="number"
                  min={0}
                  max={60000}
                  value={selectedNode.retryPolicy.maxBackoffMs ?? 10000}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      retryPolicy: {
                        maxBackoffMs: Number(e.target.value) || 0,
                      },
                    })
                  }
                  className={`${inputClass} font-mono tabular-nums`}
                />
              </div>
              <div>
                <label
                  htmlFor="inspector-backoff-mult"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Backoff Multiplier
                </label>
                <input
                  id="inspector-backoff-mult"
                  type="number"
                  step={0.5}
                  min={1}
                  max={10}
                  value={selectedNode.retryPolicy.backoffMultiplier ?? 2}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      retryPolicy: {
                        backoffMultiplier: Number(e.target.value) || 1,
                      },
                    })
                  }
                  className={`${inputClass} font-mono tabular-nums`}
                />
              </div>
              <div className="flex items-end pb-1.5">
                <label
                  htmlFor="inspector-backoff-jitter"
                  className="flex cursor-pointer items-center gap-2 text-xs text-zinc-300"
                >
                  <input
                    id="inspector-backoff-jitter"
                    type="checkbox"
                    checked={selectedNode.retryPolicy.jitter ?? true}
                    onChange={(e) =>
                      onUpdateNode(selectedNode.id, {
                        retryPolicy: { jitter: e.target.checked },
                      })
                    }
                    className="h-3.5 w-3.5 rounded border-white/20 bg-[#090A0D] accent-[#5E6AD2]"
                  />
                  Jitter
                </label>
              </div>
            </div>
          </div>

          {/* Conditional Execution */}
          <div className="space-y-1.5 border-t border-white/[0.06] pt-3">
            <label
              htmlFor="inspector-when"
              className="block text-[11px] font-medium text-zinc-400"
            >
              Conditional Execution Predicate (when JSON)
            </label>
            <textarea
              id="inspector-when"
              rows={3}
              placeholder='{"op": "EQ", "path": "tasks.prev.output.status", "value": "OK"}'
              value={selectedNode.whenJson}
              onChange={(e) =>
                onUpdateNode(selectedNode.id, { whenJson: e.target.value })
              }
              className={textareaClass}
            />
          </div>
        </div>
      </div>
    );
  }

  // Default: Workflow Metadata & Validation Summary
  return (
    <div className="flex h-full flex-col bg-[#0F1116]">
      <div className="flex items-center justify-between border-b border-white/[0.06] px-3.5 py-2.5">
        <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
          Workflow &amp; Validation
        </p>
        <StatusBadge
          status={validation.valid ? "HEALTHY" : "FAILED"}
          label={
            validation.valid
              ? "Valid DAG"
              : `${validation.errorCount} error${validation.errorCount === 1 ? "" : "s"}`
          }
        />
      </div>

      <div className="flex-1 space-y-4 overflow-y-auto p-3.5">
        <div className="space-y-2.5">
          <div>
            <label
              htmlFor="designer-workflow-name"
              className="mb-1 block text-[11px] font-medium text-zinc-400"
            >
              Workflow Name
            </label>
            <input
              id="designer-workflow-name"
              type="text"
              placeholder="e.g. nightly-order-reconciliation"
              value={draft.name}
              onChange={(e) => onUpdateMeta({ name: e.target.value })}
              className={inputClass}
            />
          </div>

          <div>
            <label
              htmlFor="designer-workflow-goal"
              className="mb-1 block text-[11px] font-medium text-zinc-400"
            >
              Workflow Goal
            </label>
            <textarea
              id="designer-workflow-goal"
              rows={2}
              placeholder="Describe the orchestration objective..."
              value={draft.goal}
              onChange={(e) => onUpdateMeta({ goal: e.target.value })}
              className="w-full rounded-md border border-white/[0.09] bg-[#090A0D] p-2 text-xs text-[#EDEDEF] placeholder:text-zinc-500 focus:border-[#5E6AD2] focus:outline-none"
            />
          </div>
        </div>

        <div className="border-t border-white/[0.06] pt-3">
          <div className="mb-2 flex items-center justify-between text-[11px]">
            <span className="font-semibold uppercase tracking-wider text-zinc-400">
              Validation Issues ({validation.issues.length})
            </span>
            <span className="font-mono text-zinc-500">
              depth: {validation.maxDepth}
            </span>
          </div>

          {validation.issues.length === 0 ? (
            <p className="rounded-md border border-emerald-500/25 bg-emerald-500/[0.06] px-3 py-2 text-xs text-emerald-300">
              DAG structure and task configurations satisfy backend constraints.
            </p>
          ) : (
            <div className="space-y-1.5">
              {validation.issues.map((issue) => (
                <button
                  key={issue.id}
                  type="button"
                  onClick={() => {
                    if (issue.nodeId) onSelectNode(issue.nodeId);
                  }}
                  className={`flex w-full items-start gap-2 rounded-md border px-2.5 py-2 text-left text-[11px] transition-colors ${
                    issue.severity === "error"
                      ? "border-rose-500/30 bg-rose-500/[0.07] text-rose-200 hover:bg-rose-500/[0.12]"
                      : "border-amber-500/30 bg-amber-500/[0.07] text-amber-200 hover:bg-amber-500/[0.12]"
                  }`}
                >
                  {issue.severity === "error" ? (
                    <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-rose-400" />
                  ) : (
                    <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-400" />
                  )}
                  <span className="min-w-0 flex-1">{issue.message}</span>
                </button>
              ))}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
