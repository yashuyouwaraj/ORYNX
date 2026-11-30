"use client";

import type { ReactNode } from "react";

export interface StatTileProps {
  label: string;
  value: string | number;
  meta?: string;
  tone?: "default" | "success" | "info" | "warning" | "error";
  icon?: ReactNode;
}

const VALUE_TONE_CLASS: Record<NonNullable<StatTileProps["tone"]>, string> = {
  default: "text-[#EDEDEF]",
  success: "text-emerald-400",
  info: "text-cyan-400",
  warning: "text-amber-400",
  error: "text-rose-400",
};

export function StatTile({
  label,
  value,
  meta,
  tone = "default",
  icon,
}: StatTileProps) {
  return (
    <div className="flex flex-col justify-between px-4 py-3">
      <div className="flex items-center justify-between gap-2">
        <span className="text-[11px] font-medium uppercase tracking-[0.04em] text-zinc-500">
          {label}
        </span>
        {icon && <span className="text-zinc-500">{icon}</span>}
      </div>
      <div className="mt-1.5 flex items-baseline gap-2">
        <span
          className={`font-mono text-xl font-semibold tracking-tight tabular-nums ${VALUE_TONE_CLASS[tone]}`}
        >
          {value}
        </span>
        {meta && (
          <span className="truncate font-mono text-[11px] tabular-nums text-zinc-500">
            {meta}
          </span>
        )}
      </div>
    </div>
  );
}

export function StatStrip({ children }: { children: ReactNode }) {
  return (
    <div className="grid grid-cols-2 divide-x divide-y divide-white/[0.06] overflow-hidden rounded-lg border border-white/[0.08] bg-[#0F1116] sm:grid-cols-3 lg:grid-cols-6 lg:divide-y-0">
      {children}
    </div>
  );
}
