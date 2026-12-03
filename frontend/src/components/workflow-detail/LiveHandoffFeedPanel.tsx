"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  ArrowRight,
  Bot,
  Radio,
  RefreshCw,
  WifiOff,
} from "lucide-react";

import { EmptyState, LoadingSkeleton } from "@/components/ui/StateViews";
import { formatHandoffPayloadPreview } from "@/lib/agents/helpers";
import type { WebSocketConnectionState } from "@/services/websocket";
import type { AgentMessage } from "@/types/agent";

export interface LiveHandoffFeedPanelProps {
  messages: AgentMessage[];
  loading: boolean;
  error: string | null;
  connectionState: WebSocketConnectionState;
  executionId: number | null;
  onRefresh: () => void;
}

function connectionBadge(state: WebSocketConnectionState): {
  label: string;
  className: string;
} {
  switch (state) {
    case "connected":
      return {
        label: "Live STOMP Connected",
        className:
          "border-emerald-500/40 bg-emerald-500/12 text-emerald-300",
      };
    case "reconnecting":
      return {
        label: "Reconnecting…",
        className: "border-amber-500/40 bg-amber-500/12 text-amber-300",
      };
    case "connecting":
      return {
        label: "Connecting…",
        className: "border-sky-500/40 bg-sky-500/12 text-sky-300",
      };
    case "error":
      return {
        label: "Stream Error",
        className: "border-rose-500/40 bg-rose-500/12 text-rose-300",
      };
    case "disconnected":
    default:
      return {
        label: "Stream Disconnected",
        className: "border-zinc-500/40 bg-zinc-500/12 text-zinc-300",
      };
  }
}

function formatTs(ts?: number | null): string {
  if (!ts) return "—";
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return String(ts);
  }
}

export default function LiveHandoffFeedPanel({
  messages,
  loading,
  error,
  connectionState,
  executionId,
  onRefresh,
}: LiveHandoffFeedPanelProps) {
  const badge = connectionBadge(connectionState);

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-[#30363D] bg-[#111418] px-3 py-2">
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <span
            className={`inline-flex items-center gap-1.5 rounded border px-2 py-0.5 font-mono text-[11px] font-medium ${badge.className}`}
          >
            {connectionState === "connected" ? (
              <Radio className="h-3 w-3" aria-hidden="true" />
            ) : (
              <WifiOff className="h-3 w-3" aria-hidden="true" />
            )}
            {badge.label}
          </span>
          <span className="font-mono text-[11px] text-[#9AA3AD]">
            {executionId !== null
              ? `Execution #${executionId}`
              : "Listening for workflow handoffs"}
          </span>
        </div>
        <Button
          size="small"
          variant="outlined"
          startIcon={<RefreshCw className="h-3.5 w-3.5" />}
          onClick={onRefresh}
          disabled={loading || executionId === null}
        >
          Refresh
        </Button>
      </div>

      {connectionState === "reconnecting" && (
        <div className="rounded-md border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
          WebSocket connection interrupted; reconnecting and reconciling persisted handoffs…
        </div>
      )}

      {error && (
        <div className="flex items-center justify-between rounded-md border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-300">
          <span className="flex items-center gap-2">
            <AlertCircle className="h-4 w-4 shrink-0" />
            {error}
          </span>
          <Button size="small" variant="outlined" onClick={onRefresh}>
            Retry
          </Button>
        </div>
      )}

      {loading && messages.length === 0 ? (
        <LoadingSkeleton rows={3} height={68} />
      ) : messages.length === 0 ? (
        <EmptyState
          icon={<Bot className="h-6 w-6 text-[#9AA3AD]" />}
          title="No agent handoffs recorded"
          description={
            executionId !== null
              ? `Execution #${executionId} has not emitted any durable agent-to-agent handoffs yet. Handoffs appear live here when tasks assigned to active agents complete.`
              : "Start an execution with assigned agents to observe durable handoffs in real time."
          }
        />
      ) : (
        <div className="space-y-2.5">
          {messages.map((msg) => {
            const payloadPreview = formatHandoffPayloadPreview(msg.payloadJson);
            return (
              <div
                key={msg.idempotencyKey || String(msg.id)}
                className="space-y-2 rounded-lg border border-[#30363D] bg-[#111418] p-3.5"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-1.5 font-mono text-xs text-[#E6E8EB]">
                    <span className="rounded border border-[#2F8F83]/45 bg-[#2F8F83]/15 px-2 py-0.5 text-[#4FB8A9]">
                      {msg.fromAgentKey}
                    </span>
                    <span className="text-[#9AA3AD]">({msg.sourceTaskKey})</span>
                    <ArrowRight
                      className="h-3.5 w-3.5 text-[#9AA3AD]"
                      aria-hidden="true"
                    />
                    <span className="rounded border border-sky-500/40 bg-sky-500/12 px-2 py-0.5 text-sky-300">
                      {msg.toAgentKey}
                    </span>
                    <span className="text-[#9AA3AD]">({msg.targetTaskKey})</span>
                  </div>
                  <div className="flex items-center gap-2 font-mono text-[10px] text-[#9AA3AD]">
                    <span className="rounded border border-[#30363D] bg-[#161A1F] px-1.5 py-0.5 text-[#C9D1D9]">
                      {msg.messageType}
                    </span>
                    <span>exec #{msg.executionId}</span>
                    <span>gen {msg.generation}</span>
                    <span>{formatTs(msg.createdAt)}</span>
                  </div>
                </div>

                {msg.correlationId && (
                  <div className="font-mono text-[10px] text-[#9AA3AD]">
                    correlationId: {msg.correlationId}
                  </div>
                )}

                {payloadPreview && (
                  <div>
                    <div className="mb-1 text-[10px] uppercase tracking-wider text-[#9AA3AD]">
                      Sanitized Handoff Payload
                    </div>
                    <pre className="max-h-40 overflow-auto rounded border border-[#30363D] bg-[#0B0E11] p-2.5 font-mono text-[11px] text-[#C9D1D9]">
                      {payloadPreview}
                    </pre>
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
