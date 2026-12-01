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
  default: "text-[#E6E8EB]",
  success: "text-[#5CC293]",
  info: "text-[#7BA6C9]",
  warning: "text-[#E4B87A]",
  error: "text-[#E88B8B]",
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
        <span className="text-[11px] font-medium uppercase tracking-[0.04em] text-[#9AA3AD]">
          {label}
        </span>
        {icon && <span className="text-[#9AA3AD]">{icon}</span>}
      </div>
      <div className="mt-1.5 flex items-baseline gap-2">
        <span
          className={`font-mono text-xl font-semibold tracking-tight tabular-nums ${VALUE_TONE_CLASS[tone]}`}
        >
          {value}
        </span>
        {meta && (
          <span className="truncate font-mono text-[11px] tabular-nums text-[#9AA3AD]">
            {meta}
          </span>
        )}
      </div>
    </div>
  );
}

export function StatStrip({ children }: { children: ReactNode }) {
  return (
    <div className="grid grid-cols-2 divide-x divide-y divide-[#30363D] overflow-hidden rounded-lg border border-[#30363D] bg-[#161A1F] sm:grid-cols-3 lg:grid-cols-6 lg:divide-y-0">
      {children}
    </div>
  );
}
