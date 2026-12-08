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
  UP: { tone: "success" },
  CONNECTED: { tone: "success" },
  ACTIVE: { tone: "success" },

  RUNNING: { tone: "info", pulse: true },
  IN_PROGRESS: { tone: "info", pulse: true },
  CONNECTING: { tone: "info", pulse: true },
  INFO: { tone: "info" },
  INSTRUMENTED: { tone: "info" },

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
  DOWN: { tone: "error" },

  CANCELLED: { tone: "neutral" },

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
      "border-[#2FA376]/40 bg-[#2FA376]/12 text-[#56CFA0]",
    dot: "bg-[#56CFA0]",
  },
  info: {
    container: "border-[#4C82D8]/40 bg-[#4C82D8]/12 text-[#7AA8F0]",
    dot: "bg-[#7AA8F0]",
  },
  warning: {
    container: "border-[#E0A94B]/40 bg-[#E0A94B]/12 text-[#F0C674]",
    dot: "bg-[#E0A94B]",
  },
  error: {
    container: "border-[#E06C75]/40 bg-[#E06C75]/12 text-[#F28F97]",
    dot: "bg-[#E06C75]",
  },
  accent: {
    container: "border-[#F59E3F]/45 bg-[#F59E3F]/14 text-[#F7B267]",
    dot: "bg-[#F59E3F]",
  },
  neutral: {
    container: "border-[#243656] bg-[#12203A] text-[#9FB1CA]",
    dot: "bg-[#7489A8]",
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
