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
      "border-[#3D9970]/40 bg-[#3D9970]/12 text-[#5CC293]",
    dot: "bg-[#5CC293]",
  },
  info: {
    container: "border-[#5C85A6]/40 bg-[#5C85A6]/12 text-[#7BA6C9]",
    dot: "bg-[#7BA6C9]",
  },
  warning: {
    container: "border-[#D6A35D]/40 bg-[#D6A35D]/12 text-[#E4B87A]",
    dot: "bg-[#D6A35D]",
  },
  error: {
    container: "border-[#D96C6C]/40 bg-[#D96C6C]/12 text-[#E88B8B]",
    dot: "bg-[#D96C6C]",
  },
  accent: {
    container: "border-[#2F8F83]/45 bg-[#2F8F83]/14 text-[#4FB8A9]",
    dot: "bg-[#3AA394]",
  },
  neutral: {
    container: "border-[#30363D] bg-[#20252B] text-[#9AA3AD]",
    dot: "bg-[#737D88]",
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
