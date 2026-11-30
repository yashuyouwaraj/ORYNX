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
          <h2 className="text-sm font-semibold tracking-[-0.01em] text-[#EDEDEF]">
            {title}
          </h2>
          {count !== undefined && (
            <span className="rounded border border-white/[0.08] bg-white/[0.04] px-1.5 py-0.5 font-mono text-[11px] tabular-nums text-zinc-400">
              {count}
            </span>
          )}
        </div>
        {subtitle && (
          <p className="mt-0.5 text-xs text-zinc-500">{subtitle}</p>
        )}
      </div>

      {actions && (
        <div className="flex flex-wrap items-center gap-2">{actions}</div>
      )}
    </div>
  );
}
