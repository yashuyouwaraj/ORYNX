"use client";

import { useState } from "react";
import { Terminal, AlertTriangle, CheckCircle2, Clock } from "lucide-react";

export interface SandboxExecutionEntry {
  taskKey: string;
  taskType: string;
  status: string;
  stdout?: string;
  stderr?: string;
  exitCode?: number | null;
  durationMs?: number | null;
  errorMessage?: string | null;
  runtimeId?: string;
}

interface SandboxTerminalPanelProps {
  entries: SandboxExecutionEntry[];
}

export default function SandboxTerminalPanel({ entries }: SandboxTerminalPanelProps) {
  const [selectedKey, setSelectedKey] = useState<string>(entries[0]?.taskKey ?? "");
  const active = entries.find((e) => e.taskKey === selectedKey) ?? entries[0];

  if (entries.length === 0) {
    return (
      <div className="rounded-xl border border-zinc-800/80 bg-zinc-950/60 p-4 text-xs text-zinc-400">
        No sandbox runtime executions recorded for this workflow run.
      </div>
    );
  }

  return (
    <section
      aria-label="Sandbox runtime terminal output"
      className="rounded-xl border border-zinc-800/80 bg-zinc-950/80 overflow-hidden"
    >
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-zinc-800/80 px-4 py-2.5 bg-zinc-900/60">
        <div className="flex items-center gap-2 text-xs font-medium text-zinc-200">
          <Terminal className="h-3.5 w-3.5 text-emerald-400" aria-hidden="true" />
          <span>Sandbox Terminal</span>
        </div>
        <div className="flex flex-wrap gap-1.5">
          {entries.map((entry) => {
            const isSelected = active?.taskKey === entry.taskKey;
            return (
              <button
                key={entry.taskKey}
                type="button"
                onClick={() => setSelectedKey(entry.taskKey)}
                aria-pressed={isSelected}
                className={`rounded-md px-2 py-1 text-[11px] font-mono transition ${
                  isSelected
                    ? "bg-emerald-500/20 text-emerald-200 border border-emerald-500/40"
                    : "bg-zinc-900 text-zinc-400 border border-zinc-800 hover:text-zinc-200"
                }`}
              >
                {entry.taskKey}
              </button>
            );
          })}
        </div>
      </div>

      {active && (
        <div className="p-4 space-y-3 font-mono text-xs">
          <div className="flex flex-wrap items-center gap-3 text-[11px] text-zinc-400">
            <span className="inline-flex items-center gap-1">
              {active.status === "COMPLETED" ? (
                <CheckCircle2 className="h-3 w-3 text-emerald-400" aria-hidden="true" />
              ) : (
                <AlertTriangle className="h-3 w-3 text-amber-400" aria-hidden="true" />
              )}
              <span>{active.status}</span>
            </span>
            <span>{active.taskType}</span>
            {active.runtimeId && <span>runtime: {active.runtimeId}</span>}
            {active.exitCode !== undefined && active.exitCode !== null && (
              <span>exit: {active.exitCode}</span>
            )}
            {active.durationMs !== undefined && active.durationMs !== null && (
              <span className="inline-flex items-center gap-1">
                <Clock className="h-3 w-3" aria-hidden="true" />
                {active.durationMs}ms
              </span>
            )}
          </div>

          {active.errorMessage && (
            <div className="rounded-lg border border-red-500/30 bg-red-950/30 p-3 text-red-200 whitespace-pre-wrap">
              {active.errorMessage}
            </div>
          )}

          <div>
            <div className="mb-1 text-[10px] uppercase tracking-wider text-zinc-500">stdout</div>
            <pre className="max-h-60 overflow-auto rounded-lg border border-zinc-800 bg-black/60 p-3 text-zinc-200 whitespace-pre-wrap">
              {active.stdout || "(empty)"}
            </pre>
          </div>

          {active.stderr && (
            <div>
              <div className="mb-1 text-[10px] uppercase tracking-wider text-amber-500/80">stderr</div>
              <pre className="max-h-40 overflow-auto rounded-lg border border-amber-500/20 bg-amber-950/20 p-3 text-amber-200 whitespace-pre-wrap">
                {active.stderr}
              </pre>
            </div>
          )}
        </div>
      )}
    </section>
  );
}
