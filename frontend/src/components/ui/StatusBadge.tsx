"use client";

import type { ReactNode } from "react";

export type StatusTone =
  | "success"
  | "info"
  | "warning"
  | "error"
  | "neutral"
  | "accent";

const STATUS_MAP: Record<string, { tone: StatusTone; pulse?: boolean }> = {
  COMPLETED: { tone: "success" },
  SUCCESS: { tone: "success" },
  HEALTHY: { tone: "success" },
  CONNECTED: { tone: "success" },
  ACTIVE: { tone: "success" },

  RUNNING: { tone: "info", pulse: true },
  IN_PROGRESS: { tone: "info", pulse: true },
  CONNECTING: { tone: "info", pulse: true },
  INFO: { tone: "info" },

  RETRYING: { tone: "warning" },
  RETRY: { tone: "warning" },
  WARNING: { tone: "warning" },
  PENDING: { tone: "warning" },
  RECONNECTING: { tone: "warning" },
  DEGRADED: { tone: "warning" },

  FAILED: { tone: "error" },
  FAILURE: { tone: "error" },
  CRITICAL: { tone: "error" },
  ERROR: { tone: "error" },

  CANCELLED: { tone: "accent" },

  SKIPPED: { tone: "neutral" },
  IDLE: { tone: "neutral" },
  UNAUTHENTICATED: { tone: "neutral" },
};

const TONE_CLASSES: Record<
  StatusTone,
  { container: string; dot: string }
> = {
  success: {
    container:
      "border-emerald-500/25 bg-emerald-500/10 text-emerald-300",
    dot: "bg-emerald-400",
  },
  info: {
    container: "border-cyan-500/25 bg-cyan-500/10 text-cyan-300",
    dot: "bg-cyan-400",
  },
  warning: {
    container: "border-amber-500/25 bg-amber-500/10 text-amber-300",
    dot: "bg-amber-400",
  },
  error: {
    container: "border-rose-500/25 bg-rose-500/10 text-rose-300",
    dot: "bg-rose-400",
  },
  accent: {
    container: "border-indigo-400/30 bg-indigo-500/15 text-indigo-300",
    dot: "bg-indigo-400",
  },
  neutral: {
    container: "border-white/10 bg-white/[0.04] text-zinc-400",
    dot: "bg-zinc-500",
  },
};

export interface StatusBadgeProps {
  status: string;
  label?: string;
  tone?: StatusTone;
  size?: "sm" | "md";
  icon?: ReactNode;
}

export function StatusBadge({
  status,
  label,
  tone,
  size = "sm",
  icon,
}: StatusBadgeProps) {
  const normalized = status.toUpperCase();
  const resolved = STATUS_MAP[normalized] ?? { tone: "neutral" as StatusTone };
  const activeTone = tone ?? resolved.tone;
  const classes = TONE_CLASSES[activeTone];

  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded border font-medium tracking-wide ${
        size === "sm"
          ? "px-1.5 py-0.5 text-[11px] leading-4"
          : "px-2 py-0.5 text-xs leading-5"
      } ${classes.container}`}
    >
      {icon ?? (
        <span
          aria-hidden="true"
          className={`h-1.5 w-1.5 shrink-0 rounded-full ${classes.dot} ${
            resolved.pulse ? "animate-pulse" : ""
          }`}
        />
      )}
      <span className="truncate">{label ?? status}</span>
    </span>
  );
}
