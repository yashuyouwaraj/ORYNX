"use client";

import type { ReactNode } from "react";

import { CountUp } from "@/components/reactbits/CountUp";

export interface StatTileProps {
  label: string;
  value: string | number;
  meta?: string;
  tone?: "default" | "success" | "info" | "warning" | "error";
  icon?: ReactNode;
}

const VALUE_TONE_CLASS: Record<NonNullable<StatTileProps["tone"]>, string> = {
  default: "text-[#F1F5FA]",
  success: "text-[#56CFA0]",
  info: "text-[#7AA8F0]",
  warning: "text-[#F0C674]",
  error: "text-[#F28F97]",
};

export function StatTile({
  label,
  value,
  meta,
  tone = "default",
  icon,
}: StatTileProps) {
  return (
    <div className="group flex flex-col justify-between px-4 py-3 transition-colors hover:bg-[#12203A]/55">
      <div className="flex items-center justify-between gap-2">
        <span className="text-[11px] font-medium uppercase tracking-[0.04em] text-[#9FB1CA]">
          {label}
        </span>
        {icon && <span className="text-[#9FB1CA] transition-colors group-hover:text-[#F59E3F]">{icon}</span>}
      </div>
      <div className="mt-1.5 flex items-baseline gap-2">
        <span
          className={`font-mono text-xl font-semibold tracking-tight tabular-nums ${VALUE_TONE_CLASS[tone]}`}
        >
          {typeof value === "number" ? <CountUp to={value} /> : value}
        </span>
        {meta && (
          <span className="truncate font-mono text-[11px] tabular-nums text-[#7489A8]">
            {meta}
          </span>
        )}
      </div>
    </div>
  );
}

export function StatStrip({ children }: { children: ReactNode }) {
  return (
    <div className="grid grid-cols-2 divide-x divide-y divide-[#243656] overflow-hidden rounded-lg border border-[#243656] bg-[#0C1628] sm:grid-cols-3 lg:grid-cols-6 lg:divide-y-0">
      {children}
    </div>
  );
}
