"use client";

import type { ReactNode } from "react";

export interface LogoLoopItem {
  id: string;
  label: string;
  badge?: string;
  icon?: ReactNode;
}

export interface LogoLoopProps {
  items: LogoLoopItem[];
  className?: string;
}

export function LogoLoop({ items, className = "" }: LogoLoopProps) {
  const repeated = [...items, ...items];

  return (
    <div
      className={`group relative overflow-hidden rounded-xl border border-[#243656] bg-[#0C1628]/80 py-3 ${className}`}
    >
      <div className="flex w-max animate-[orynx-marquee_28s_linear_infinite] gap-4 px-4 group-hover:[animation-play-state:paused] motion-reduce:animate-none motion-reduce:flex-wrap">
        {repeated.map((item, idx) => (
          <div
            key={`${item.id}-${idx}`}
            className="flex shrink-0 items-center gap-2.5 rounded-lg border border-[#243656] bg-[#12203A]/90 px-4 py-2 text-xs text-[#F1F5FA]"
          >
            {item.icon && <span className="text-[#F59E3F]">{item.icon}</span>}
            <span className="font-medium">{item.label}</span>
            {item.badge && (
              <span className="rounded bg-[#182948] px-1.5 py-0.5 font-mono text-[10px] text-[#9FB1CA]">
                {item.badge}
              </span>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}
