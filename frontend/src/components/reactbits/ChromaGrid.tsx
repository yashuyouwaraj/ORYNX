"use client";

import type { ReactNode } from "react";

export interface ChromaGridItem {
  id: string;
  title: string;
  subtitle: string;
  badge?: string;
  accent?: string;
  icon: ReactNode;
}

export interface ChromaGridProps {
  items: ChromaGridItem[];
  className?: string;
}

export function ChromaGrid({ items, className = "" }: ChromaGridProps) {
  return (
    <div className={`grid gap-4 sm:grid-cols-2 lg:grid-cols-3 ${className}`}>
      {items.map((item) => {
        const accent = item.accent ?? "rgba(245, 158, 63, 0.16)";
        return (
          <div
            key={item.id}
            className="group relative overflow-hidden rounded-xl border border-[#243656] bg-[#0C1628]/95 p-5 transition-colors duration-200 hover:border-[#344D78]"
          >
            <div
              aria-hidden="true"
              className="pointer-events-none absolute -right-10 -top-10 h-32 w-32 rounded-full opacity-40 blur-2xl transition-opacity duration-300 group-hover:opacity-80"
              style={{ background: accent }}
            />
            <div className="relative flex items-start justify-between gap-3">
              <div className="flex h-10 w-10 items-center justify-center rounded-lg border border-[#243656] bg-[#12203A] text-[#F59E3F]">
                {item.icon}
              </div>
              {item.badge && (
                <span className="rounded-full border border-[#243656] bg-[#070E1B] px-2.5 py-0.5 font-mono text-[10px] uppercase tracking-wider text-[#9FB1CA]">
                  {item.badge}
                </span>
              )}
            </div>
            <h3 className="relative mt-4 text-sm font-semibold text-[#F1F5FA]">
              {item.title}
            </h3>
            <p className="relative mt-1.5 text-xs leading-relaxed text-[#9FB1CA]">
              {item.subtitle}
            </p>
          </div>
        );
      })}
    </div>
  );
}
