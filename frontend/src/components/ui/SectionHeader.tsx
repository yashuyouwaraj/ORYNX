"use client";

import type { ReactNode } from "react";

export interface SectionHeaderProps {
  title: string;
  subtitle?: string;
  count?: number | string;
  actions?: ReactNode;
}

export function SectionHeader({
  title,
  subtitle,
  count,
  actions,
}: SectionHeaderProps) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div className="min-w-0">
        <div className="flex items-center gap-2">
          <h2 className="text-sm font-semibold tracking-[-0.01em] text-[#F1F5FA]">
            {title}
          </h2>
          {count !== undefined && (
            <span className="rounded border border-[#243656] bg-[#12203A] px-1.5 py-0.5 font-mono text-[11px] tabular-nums text-[#9FB1CA]">
              {count}
            </span>
          )}
        </div>
        {subtitle && (
          <p className="mt-0.5 text-xs text-[#7489A8]">{subtitle}</p>
        )}
      </div>

      {actions && (
        <div className="flex flex-wrap items-center gap-2">{actions}</div>
      )}
    </div>
  );
}
