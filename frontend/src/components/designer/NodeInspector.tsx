"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  AlertTriangle,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Copy,
  FileText,
  Plus,
  RotateCcw,
  Target,
  Trash2,
  Workflow,
} from "lucide-react";
import { useState } from "react";

import type { Agent } from "@/types/agent";
import type { Capability } from "@/types/capability";
import { filterSelectableAgents } from "@/lib/agents/helpers";
import { summarizeWorkflowSetup } from "@/lib/designer/setupStatus";
import type {
  DesignerDraft,
  DesignerEdge,
  DesignerNode,
  DesignerTaskType,
  HttpMethod,
  JoinPolicy,
  TaskPriority,
  ValidationReport,
} from "@/lib/designer/types";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  buildSanitizedTaskConfigSnippet,
  getUpstreamAncestors,
  HTTP_CALL_SNIPPETS,
  SUPPORTED_TRANSFORM_OPERATIONS,
  TRANSFORM_SNIPPETS,
  WHEN_PREDICATE_SNIPPETS,
} from "@/utils/developerExperienceHelpers";

export interface NodeInspectorProps {
  draft: DesignerDraft;
  selectedNode: DesignerNode | null;
  selectedEdge: DesignerEdge | null;
  validation: ValidationReport;
  capabilities?: Capability[];
  agents?: Agent[];
  agentsLoading?: boolean;
  agentsError?: string | null;
  onUpdateMeta: (patch: { name?: string; goal?: string }) => void;
  onUpdateNode: (
    id: string,
    patch: Partial<Omit<DesignerNode, "id" | "position">>,
  ) => void;
  onDeleteNode: (id: string) => void;
  onDeleteEdge: (id: string) => void;
  onSelectNode: (id: string) => void;
  onAddFirstNode?: () => void;
}

const TASK_TYPES: DesignerTaskType[] = [
  "HTTP_CALL",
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
];

const HTTP_METHODS: HttpMethod[] = ["GET", "POST", "PUT", "PATCH", "DELETE"];

const inputClass =
  "h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none";

const textareaClass =
  "w-full rounded-md border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none";

export default function NodeInspector({
  draft,
  selectedNode,
  selectedEdge,
  validation,
  capabilities = [],
  agents = [],
  agentsLoading = false,
  agentsError = null,
  onUpdateMeta,
  onUpdateNode,
  onDeleteNode,
  onDeleteEdge,
  onSelectNode,
  onAddFirstNode,
}: NodeInspectorProps) {
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [dataflowOpen, setDataflowOpen] = useState(true);

  const copyText = (id: string, text: string) => {
    if (typeof navigator !== "undefined" && navigator.clipboard) {
      navigator.clipboard.writeText(text).catch(() => {});
    }
    setCopiedId(id);
    setTimeout(() => {
      setCopiedId((prev) => (prev === id ? null : prev));
    }, 1500);
  };
  if (selectedEdge) {
    const sourceNode = draft.nodes.find((n) => n.id === selectedEdge.source);
    const targetNode = draft.nodes.find((n) => n.id === selectedEdge.target);

    return (
      <div className="flex h-full flex-col bg-[#0C1628]">
        <div className="border-b border-[#1B2B48] px-3.5 py-2.5">
          <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
            Dependency Edge
          </p>
          <p className="mt-0.5 font-mono text-xs text-[#F1F5FA]">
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
    const upstreamAncestors = getUpstreamAncestors(draft, selectedNode.id);

    const handleCopyTaskJson = () => {
      const snippet = buildSanitizedTaskConfigSnippet(selectedNode);
      copyText("task-json", JSON.stringify(snippet, null, 2));
    };

    const handleResetConfig = () => {
      if (selectedNode.taskType === "HTTP_CALL") {
        onUpdateNode(selectedNode.id, {
          config: {
            method: "GET",
            url: "",
            headersJson: "",
            bodyText: "",
          },
          whenJson: "",
        });
      } else if (selectedNode.taskType === "HUMAN_WAIT") {
        onUpdateNode(selectedNode.id, {
          config: {
            waitType: "APPROVAL",
            prompt: "",
            expectedSignalName: "",
            timeoutSeconds: "",
          },
          whenJson: "",
        });
      } else {
        onUpdateNode(selectedNode.id, {
          config: { rawConfigJson: "" },
          whenJson: "",
        });
      }
    };

    return (
      <div className="flex h-full flex-col bg-[#0C1628]">
        <div className="flex items-center justify-between gap-2 border-b border-[#1B2B48] px-3.5 py-2.5">
          <div className="min-w-0">
            <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
              Task Inspector
            </p>
            <p className="truncate font-mono text-xs text-cyan-300">
              {selectedNode.taskKey}
            </p>
          </div>
          <div className="flex items-center gap-1">
            <button
              type="button"
              onClick={handleCopyTaskJson}
              title="Copy sanitized task JSON"
              aria-label="Copy task JSON"
              className="inline-flex h-7 items-center gap-1 rounded border border-[#243656] bg-[#12203A] px-2 text-[10px] text-zinc-300 transition-colors hover:border-[#F59E3F] hover:text-white"
            >
              {copiedId === "task-json" ? (
                <>
                  <Check className="h-3 w-3 text-[#F7B267]" />
                  <span>Copied</span>
                </>
              ) : (
                <>
                  <Copy className="h-3 w-3" />
                  <span>JSON</span>
                </>
              )}
            </button>
            <button
              type="button"
              onClick={handleResetConfig}
              title="Reset task configuration"
              aria-label="Reset task configuration"
              className="inline-flex h-7 items-center rounded border border-[#243656] bg-[#12203A] px-1.5 text-zinc-400 transition-colors hover:border-amber-500/40 hover:text-amber-300"
            >
              <RotateCcw className="h-3 w-3" />
            </button>
            <Button
              variant="text"
              size="small"
              onClick={() => onDeleteNode(selectedNode.id)}
              aria-label="Delete selected node"
              sx={{ color: "#FDA4AF", minWidth: "auto", px: 0.75 }}
            >
              <Trash2 className="h-3.5 w-3.5" />
            </Button>
          </div>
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

            <div>
              <label
                htmlFor="inspector-task-priority"
                className="mb-1 block text-[11px] font-medium text-zinc-400"
              >
                Dispatch Priority
              </label>
              <select
                id="inspector-task-priority"
                value={selectedNode.priority ?? "NORMAL"}
                onChange={(e) =>
                  onUpdateNode(selectedNode.id, {
                    priority: e.target.value as TaskPriority,
                  })
                }
                className={inputClass}
              >
                <option value="LOW">LOW</option>
                <option value="NORMAL">NORMAL (Default)</option>
                <option value="HIGH">HIGH</option>
                <option value="CRITICAL">CRITICAL</option>
              </select>
            </div>

            {capabilities.length > 0 && (
              <div>
                <label
                  htmlFor="inspector-capability-binding"
                  className="mb-1 block text-[11px] font-medium text-zinc-400"
                >
                  Capability Registry Binding
                </label>
                <select
                  id="inspector-capability-binding"
                  value={
                    selectedNode.config.capabilityKey
                      ? `${selectedNode.config.capabilityKey}@${selectedNode.config.capabilityVersion ?? ""}`
                      : ""
                  }
                  onChange={(e) => {
                    const val = e.target.value;
                    if (!val) {
                      onUpdateNode(selectedNode.id, {
                        config: {
                          ...selectedNode.config,
                          capabilityKey: undefined,
                          capabilityVersion: undefined,
                        },
                      });
                      return;
                    }
                    const [capKey, capVer] = val.split("@");
                    const cap = capabilities.find(
                      (c) =>
                        c.capabilityKey === capKey && c.version === capVer,
                    );
                    const nextTaskType =
                      cap &&
                      TASK_TYPES.includes(cap.executionType as DesignerTaskType)
                        ? (cap.executionType as DesignerTaskType)
                        : selectedNode.taskType;
                    onUpdateNode(selectedNode.id, {
                      taskType: nextTaskType,
                      config: {
                        ...selectedNode.config,
                        capabilityKey: capKey,
                        capabilityVersion: capVer || undefined,
                      },
                    });
                  }}
                  className={inputClass}
                >
                  <option value="">None (manual taskType)</option>
                  {capabilities.map((cap) => (
                    <option
                      key={`${cap.capabilityKey}@${cap.version}`}
                      value={`${cap.capabilityKey}@${cap.version}`}
                    >
                      {cap.capabilityKey}@{cap.version} ({cap.executionType})
                      {cap.status === "DEPRECATED" ? " [DEPRECATED]" : ""}
                    </option>
                  ))}
                </select>
              </div>
            )}

            {/* Agent Assignment Picker (Step 69) */}
            <div>
              <label
                htmlFor="inspector-agent-key"
                className="mb-1 block text-[11px] font-medium text-zinc-400"
              >
                Assigned Agent (optional)
              </label>
              {(() => {
                const selectable = filterSelectableAgents(
                  agents,
                  selectedNode.agentKey,
                );
                const assignedAgent = selectedNode.agentKey
                  ? agents.find((a) => a.agentKey === selectedNode.agentKey)
                  : undefined;
                const hasUnknownAssigned =
                  Boolean(selectedNode.agentKey) && !assignedAgent;

                return (
                  <>
                    <select
                      id="inspector-agent-key"
                      value={selectedNode.agentKey ?? ""}
                      disabled={agentsLoading}
                      onChange={(e) =>
                        onUpdateNode(selectedNode.id, {
                          agentKey: e.target.value || undefined,
                        })
                      }
                      className={`${inputClass} font-mono`}
                    >
                      <option value="">
                        {agentsLoading
                          ? "Loading tenant agents..."
                          : "Unassigned (no agent)"}
                      </option>
                      {hasUnknownAssigned && selectedNode.agentKey && (
                        <option value={selectedNode.agentKey}>
                          {selectedNode.agentKey} (not in current tenant registry)
                        </option>
                      )}
                      {selectable.map((agent) => (
                        <option key={agent.id} value={agent.agentKey}>
                          {agent.displayName} ({agent.agentKey} · {agent.role})
                          {agent.status === "DISABLED" ? " [DISABLED]" : ""}
                        </option>
                      ))}
                    </select>
                    {agentsError && (
                      <p className="mt-1 text-[10px] text-amber-300">
                        Could not load agents: {agentsError}
                      </p>
                    )}
                    {!agentsLoading &&
                      !agentsError &&
                      selectable.length === 0 && (
                        <p className="mt-1 text-[10px] text-zinc-500">
                          No active agents registered. Create agents in{" "}
                          <span className="font-mono text-zinc-300">/agents</span>.
                        </p>
                      )}
                    {assignedAgent?.status === "DISABLED" && (
                      <p className="mt-1 text-[10px] text-amber-300">
                        Assigned agent is DISABLED; execution start/retry will reject it until re-enabled or reassigned.
                      </p>
                    )}
                  </>
                );
              })()}
            </div>
          </div>

          {/* Task Type Configuration */}
          {selectedNode.taskType === "HTTP_CALL" ? (
            <div className="space-y-2.5 border-t border-[#1B2B48] pt-3">
              <div className="flex flex-wrap items-center justify-between gap-1.5">
                <p className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
                  HTTP Call Configuration
                </p>
                <div className="flex flex-wrap gap-1">
                  {HTTP_CALL_SNIPPETS.map((preset) => (
                    <button
                      key={preset.id}
                      type="button"
                      onClick={() =>
                        onUpdateNode(selectedNode.id, {
                          config: {
                            method: preset.method,
                            url: preset.url,
                            headersJson: preset.headersJson,
                            bodyText: preset.bodyText,
                          },
                        })
                      }
                      className="rounded border border-[#243656] bg-[#12203A] px-1.5 py-0.5 text-[10px] text-[#F7B267] transition-colors hover:border-[#F59E3F]"
                    >
                      {preset.label}
                    </button>
                  ))}
                </div>
              </div>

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

              <p className="text-[10px] leading-relaxed text-zinc-500">
                SSRF guard: public <span className="font-mono">http/https</span>{" "}
                URLs only, no embedded credentials, max 32 KB response.{" "}
                <span className="font-mono">{"{{secret:KEY}}"}</span> is
                resolved only in headers/body and must exist in Tenant Secrets.
              </p>
            </div>
          ) : selectedNode.taskType === "HUMAN_WAIT" ? (
            <div className="space-y-2.5 border-t border-[#1B2B48] pt-3">
              <p className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
                Human Wait Configuration
              </p>

              <div className="grid grid-cols-2 gap-2">
                <div>
                  <label
                    htmlFor="inspector-hw-type"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Wait Type
                  </label>
                  <select
                    id="inspector-hw-type"
                    value={selectedNode.config.waitType ?? "APPROVAL"}
                    onChange={(e) => {
                      const nextType = e.target.value as "APPROVAL" | "SIGNAL";
                      onUpdateNode(selectedNode.id, {
                        config: {
                          waitType: nextType,
                          ...(nextType === "APPROVAL"
                            ? { expectedSignalName: "" }
                            : {}),
                        },
                      });
                    }}
                    className={inputClass}
                  >
                    <option value="APPROVAL">APPROVAL</option>
                    <option value="SIGNAL">SIGNAL</option>
                  </select>
                </div>

                <div>
                  <label
                    htmlFor="inspector-hw-timeout"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Timeout (sec, optional)
                  </label>
                  <input
                    id="inspector-hw-timeout"
                    type="number"
                    min={10}
                    max={2592000}
                    placeholder="e.g. 3600"
                    value={selectedNode.config.timeoutSeconds ?? ""}
                    onChange={(e) =>
                      onUpdateNode(selectedNode.id, {
                        config: { timeoutSeconds: e.target.value },
                      })
                    }
                    className={`${inputClass} font-mono`}
                  />
                </div>
              </div>

              {(selectedNode.config.waitType ?? "APPROVAL") === "SIGNAL" && (
                <div>
                  <label
                    htmlFor="inspector-hw-signal"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Expected Signal Name
                  </label>
                  <input
                    id="inspector-hw-signal"
                    type="text"
                    placeholder="e.g. qa_passed"
                    value={selectedNode.config.expectedSignalName ?? ""}
                    onChange={(e) =>
                      onUpdateNode(selectedNode.id, {
                        config: { expectedSignalName: e.target.value },
                      })
                    }
                    className={`${inputClass} font-mono`}
                  />
                </div>
              )}

              <div>
                <label
                  htmlFor="inspector-hw-prompt"
                  className="mb-1 block text-[11px] text-zinc-400"
                >
                  Operator Prompt (supports {"{{input.*}}"} &{" "}
                  {"{{tasks.<key>.output.*}}"})
                </label>
                <textarea
                  id="inspector-hw-prompt"
                  rows={3}
                  maxLength={1000}
                  placeholder="Approve production deployment for {{input.env}}"
                  value={selectedNode.config.prompt ?? ""}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      config: { prompt: e.target.value },
                    })
                  }
                  className={textareaClass}
                />
              </div>

              <p className="text-[10px] leading-relaxed text-zinc-500">
                Pauses execution until approved/signalled via{" "}
                <span className="font-mono">/approvals</span>. Downstream tasks
                can read response fields via{" "}
                <span className="font-mono">
                  {`{{tasks.${selectedNode.taskKey || "wait"}.output.<field>}}`}
                </span>
                . Secrets (<span className="font-mono">{"{{secret:...}}"}</span>
                ) are prohibited.
              </p>
            </div>
          ) : (
            <div className="space-y-2 border-t border-[#1B2B48] pt-3">
              <div className="flex flex-wrap items-center justify-between gap-1.5">
                <label
                  htmlFor="inspector-raw-config"
                  className="block text-[11px] font-medium text-zinc-400"
                >
                  Task Config JSON (optional)
                </label>
                {selectedNode.taskType === "TRANSFORM" && (
                  <div className="flex flex-wrap gap-1">
                    {TRANSFORM_SNIPPETS.map((preset) => (
                      <button
                        key={preset.id}
                        type="button"
                        onClick={() =>
                          onUpdateNode(selectedNode.id, {
                            config: { rawConfigJson: preset.rawConfigJson },
                          })
                        }
                        className="rounded border border-[#243656] bg-[#12203A] px-1.5 py-0.5 font-mono text-[10px] text-[#F7B267] transition-colors hover:border-[#F59E3F]"
                      >
                        {preset.label}
                      </button>
                    ))}
                  </div>
                )}
              </div>
              <textarea
                id="inspector-raw-config"
                rows={4}
                placeholder='{"message": "{{tasks.step1.output.body}}"}'
                value={selectedNode.config.rawConfigJson ?? ""}
                onChange={(e) =>
                  onUpdateNode(selectedNode.id, {
                    config: { rawConfigJson: e.target.value },
                  })
                }
                className={textareaClass}
              />
              {selectedNode.taskType === "TRANSFORM" && (
                <p className="text-[10px] leading-relaxed text-zinc-500">
                  Supported operations:{" "}
                  <span className="font-mono text-zinc-400">
                    {SUPPORTED_TRANSFORM_OPERATIONS.join(", ")}
                  </span>
                </p>
              )}
              {selectedNode.taskType === "SIMULATED" && (
                <p className="text-[10px] leading-relaxed text-zinc-500">
                  Supported keys:{" "}
                  <span className="font-mono text-zinc-400">
                    delayMs (0–10000), failureProbability (0.0–1.0), forceFail,
                    failUntilAttempt
                  </span>
                </p>
              )}
            </div>
          )}

          {/* Upstream Outputs & Dataflow Expression Helper */}
          <div className="space-y-2 border-t border-[#1B2B48] pt-3">
            <button
              type="button"
              onClick={() => setDataflowOpen((v) => !v)}
              className="flex w-full items-center justify-between text-left text-[11px] font-semibold uppercase tracking-wider text-zinc-400 hover:text-zinc-200"
            >
              <span>
                Upstream Outputs ({upstreamAncestors.length})
              </span>
              {dataflowOpen ? (
                <ChevronDown className="h-3.5 w-3.5" />
              ) : (
                <ChevronRight className="h-3.5 w-3.5" />
              )}
            </button>
            {dataflowOpen && (
              <div className="space-y-2 rounded-md border border-[#1B2B48] bg-[#070E1B] p-2.5 text-[11px]">
                {upstreamAncestors.length === 0 ? (
                  <p className="text-zinc-500">
                    Connect an upstream task edge to reference its outputs via{" "}
                    <span className="font-mono text-zinc-400">
                      {"{{tasks.<key>.output.<field>}}"}
                    </span>
                    .
                  </p>
                ) : (
                  upstreamAncestors.map((anc) => (
                    <div key={anc.taskKey} className="space-y-1">
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-mono font-medium text-[#F1F5FA]">
                          {anc.taskKey}
                        </span>
                        <span className="font-mono text-[10px] text-zinc-500">
                          {anc.taskType}
                        </span>
                      </div>
                      {anc.fields.length === 0 ? (
                        <p className="text-[10px] text-zinc-500">
                          No structured output fields.
                        </p>
                      ) : (
                        <div className="flex flex-wrap gap-1">
                          {anc.fields.map((f) => {
                            const expr = `{{tasks.${anc.taskKey}.output.${f.field}}}`;
                            const copyKey = `expr-${anc.taskKey}-${f.field}`;
                            return (
                              <button
                                key={f.field}
                                type="button"
                                title={`${f.description} — click to copy ${expr}`}
                                onClick={() => copyText(copyKey, expr)}
                                className="inline-flex items-center gap-1 rounded border border-[#243656] bg-[#0C1628] px-1.5 py-0.5 font-mono text-[10px] text-[#F7B267] transition-colors hover:border-[#F59E3F]"
                              >
                                {copiedId === copyKey ? (
                                  <Check className="h-2.5 w-2.5" />
                                ) : (
                                  <Copy className="h-2.5 w-2.5 opacity-70" />
                                )}
                                <span>.{f.field}</span>
                              </button>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  ))
                )}
              </div>
            )}
          </div>

          {/* Timeout & Retry Policy */}
          <div className="space-y-2.5 border-t border-[#1B2B48] pt-3">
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
                    className="h-3.5 w-3.5 rounded border-white/20 bg-[#070E1B] accent-[#F59E3F]"
                  />
                  Jitter
                </label>
              </div>
            </div>
          </div>

          {/* Conditional Execution */}
          <div className="space-y-1.5 border-t border-[#1B2B48] pt-3">
            <div className="flex flex-wrap items-center justify-between gap-1.5">
              <label
                htmlFor="inspector-when"
                className="block text-[11px] font-medium text-zinc-400"
              >
                Conditional Execution Predicate (when JSON)
              </label>
              <div className="flex flex-wrap gap-1">
                {WHEN_PREDICATE_SNIPPETS.map((preset) => (
                  <button
                    key={preset.id}
                    type="button"
                    onClick={() =>
                      onUpdateNode(selectedNode.id, {
                        whenJson: preset.whenJson,
                      })
                    }
                    className="rounded border border-[#243656] bg-[#12203A] px-1.5 py-0.5 text-[10px] text-[#F7B267] transition-colors hover:border-[#F59E3F]"
                  >
                    {preset.label}
                  </button>
                ))}
              </div>
            </div>
            <textarea
              id="inspector-when"
              rows={3}
              placeholder='{"operator": "EQ", "left": "{{tasks.prev.output.statusCode}}", "right": 200}'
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

  // Default: Workflow Setup & Guided Validation
  const setup = summarizeWorkflowSetup(draft, validation);

  return (
    <div className="flex h-full flex-col bg-[#0C1628]">
      <div className="flex items-center justify-between gap-2 border-b border-[#1B2B48] px-3.5 py-2.5">
        <div className="min-w-0">
          <p className="text-xs font-semibold tracking-tight text-[#F1F5FA]">
            Workflow setup
          </p>
          <p className="text-[10px] text-[#7489A8]">
            depth {validation.maxDepth} · {draft.nodes.length} node
            {draft.nodes.length === 1 ? "" : "s"}
          </p>
        </div>
        <span
          className={`inline-flex shrink-0 items-center gap-1 rounded-full border px-2.5 py-0.5 font-mono text-[10px] font-medium transition-colors ${
            validation.valid
              ? "border-emerald-500/35 bg-emerald-500/10 text-emerald-300"
              : "border-[#F59E3F]/40 bg-[#F59E3F]/10 text-[#F7B267]"
          }`}
        >
          {validation.valid && (
            <CheckCircle2 className="h-3 w-3" aria-hidden="true" />
          )}
          {setup.summaryLabel}
        </span>
      </div>

      <div className="flex-1 space-y-3 overflow-y-auto p-3.5">
        {/* Card 1: Workflow Name */}
        <div
          className={`rounded-lg border p-3 transition-colors ${
            setup.hasName
              ? "border-[#1B2B48] bg-[#070E1B]/70"
              : "border-[#F59E3F]/35 bg-[#12203A]/55"
          }`}
        >
          <div className="flex items-start justify-between gap-2">
            <div className="flex items-center gap-2">
              <FileText
                className={`h-3.5 w-3.5 shrink-0 ${
                  setup.hasName ? "text-emerald-400" : "text-[#F59E3F]"
                }`}
                aria-hidden="true"
              />
              <label
                htmlFor="designer-workflow-name"
                className="text-xs font-semibold text-[#F1F5FA]"
              >
                Give your workflow a name
              </label>
            </div>
            {setup.hasName && (
              <CheckCircle2
                className="h-3.5 w-3.5 shrink-0 text-emerald-400"
                aria-label="Workflow name complete"
              />
            )}
          </div>
          <p className="mt-1 text-[11px] leading-relaxed text-[#9FB1CA]">
            Choose a recognizable name so you can find this workflow later.
          </p>
          <input
            id="designer-workflow-name"
            type="text"
            placeholder="e.g. nightly-order-reconciliation"
            value={draft.name}
            onChange={(e) => onUpdateMeta({ name: e.target.value })}
            className={`${inputClass} mt-2`}
          />
        </div>

        {/* Card 2: Workflow Goal */}
        <div
          className={`rounded-lg border p-3 transition-colors ${
            setup.hasGoal
              ? "border-[#1B2B48] bg-[#070E1B]/70"
              : "border-[#F59E3F]/35 bg-[#12203A]/55"
          }`}
        >
          <div className="flex items-start justify-between gap-2">
            <div className="flex items-center gap-2">
              <Target
                className={`h-3.5 w-3.5 shrink-0 ${
                  setup.hasGoal ? "text-emerald-400" : "text-[#F59E3F]"
                }`}
                aria-hidden="true"
              />
              <label
                htmlFor="designer-workflow-goal"
                className="text-xs font-semibold text-[#F1F5FA]"
              >
                What should this workflow accomplish?
              </label>
            </div>
            {setup.hasGoal && (
              <CheckCircle2
                className="h-3.5 w-3.5 shrink-0 text-emerald-400"
                aria-label="Workflow goal complete"
              />
            )}
          </div>
          <p className="mt-1 text-[11px] leading-relaxed text-[#9FB1CA]">
            Describe the outcome this workflow is designed to achieve.
          </p>
          <textarea
            id="designer-workflow-goal"
            rows={2}
            placeholder="Describe the automation outcome..."
            value={draft.goal}
            onChange={(e) => onUpdateMeta({ goal: e.target.value })}
            className="mt-2 w-full rounded-md border border-[#243656] bg-[#070E1B] p-2 text-xs text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none"
          />
        </div>

        {/* Card 3: First Task Node */}
        <div
          className={`rounded-lg border p-3 transition-colors ${
            setup.hasTask
              ? "border-[#1B2B48] bg-[#070E1B]/70"
              : "border-[#F59E3F]/35 bg-[#12203A]/55"
          }`}
        >
          <div className="flex items-start justify-between gap-2">
            <div className="flex items-center gap-2">
              <Workflow
                className={`h-3.5 w-3.5 shrink-0 ${
                  setup.hasTask ? "text-emerald-400" : "text-[#F59E3F]"
                }`}
                aria-hidden="true"
              />
              <span className="text-xs font-semibold text-[#F1F5FA]">
                Your workflow needs its first task
              </span>
            </div>
            {setup.hasTask && (
              <CheckCircle2
                className="h-3.5 w-3.5 shrink-0 text-emerald-400"
                aria-label="First task added"
              />
            )}
          </div>
          <p className="mt-1 text-[11px] leading-relaxed text-[#9FB1CA]">
            {setup.hasTask
              ? `${draft.nodes.length} task node${draft.nodes.length === 1 ? "" : "s"} configured on the canvas.`
              : "Add an action or task node to begin building your automation."}
          </p>
          {!setup.hasTask && onAddFirstNode && (
            <button
              type="button"
              onClick={onAddFirstNode}
              className="mt-2.5 inline-flex cursor-pointer items-center gap-1.5 rounded-md border border-[#F59E3F]/50 bg-[#F59E3F]/15 px-3 py-1.5 text-xs font-semibold text-[#F7B267] transition-colors hover:bg-[#F59E3F]/25"
            >
              <Plus className="h-3.5 w-3.5" aria-hidden="true" />
              Add first node
            </button>
          )}
        </div>

        {/* Node & DAG Structural Issues (if any beyond the 3 setup items) */}
        {setup.otherIssues.length > 0 && (
          <div className="border-t border-[#1B2B48] pt-3">
            <p className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[#9FB1CA]">
              Node &amp; DAG Checks ({setup.otherIssues.length})
            </p>
            <div className="space-y-1.5">
              {setup.otherIssues.map((issue) => (
                <button
                  key={issue.id}
                  type="button"
                  onClick={() => {
                    if (issue.nodeId) onSelectNode(issue.nodeId);
                  }}
                  className={`flex w-full cursor-pointer items-start gap-2 rounded-md border px-2.5 py-2 text-left text-[11px] transition-colors ${
                    issue.severity === "error"
                      ? "border-[#E06C75]/35 bg-[#111B2E] text-[#F1F5FA] hover:border-[#E06C75]/55"
                      : "border-amber-500/30 bg-amber-500/[0.07] text-amber-200 hover:bg-amber-500/[0.12]"
                  }`}
                >
                  {issue.severity === "error" ? (
                    <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#E06C75]" />
                  ) : (
                    <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-400" />
                  )}
                  <span className="min-w-0 flex-1">{issue.message}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {validation.valid && (
          <div className="flex items-center gap-2 rounded-lg border border-emerald-500/30 bg-emerald-500/[0.07] px-3 py-2.5 text-xs text-emerald-300">
            <CheckCircle2 className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span>Your workflow is ready to create or run.</span>
          </div>
        )}
      </div>
    </div>
  );
}
