"use client";

import { useState, type ReactNode } from "react";

export interface CardSwapItem {
  id: string;
  label: string;
  title: string;
  description: string;
  content: ReactNode;
}

export interface CardSwapProps {
  items: CardSwapItem[];
  className?: string;
}

export function CardSwap({ items, className = "" }: CardSwapProps) {
  const [activeIndex, setActiveIndex] = useState(0);
  const current = items[activeIndex] ?? items[0];

  if (!current) return null;

  return (
    <div className={`grid gap-6 lg:grid-cols-12 lg:items-center ${className}`}>
      <div className="space-y-2.5 lg:col-span-5">
        {items.map((item, idx) => {
          const isActive = idx === activeIndex;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => setActiveIndex(idx)}
              className={`w-full cursor-pointer rounded-xl border p-4 text-left transition-all ${
                isActive
                  ? "border-[#F59E3F]/60 bg-[#12203A] shadow-[0_0_24px_rgba(245,158,63,0.1)]"
                  : "border-[#1B2B48] bg-[#0C1628]/70 hover:border-[#243656] hover:bg-[#0C1628]"
              }`}
            >
              <div className="flex items-center justify-between gap-2">
                <span className="font-mono text-[10px] uppercase tracking-wider text-[#F7B267]">
                  {item.label}
                </span>
                <span className="font-mono text-[10px] text-[#7489A8]">
                  0{idx + 1}
                </span>
              </div>
              <p className="mt-1 text-sm font-semibold text-[#F1F5FA]">
                {item.title}
              </p>
              <p className="mt-1 text-xs leading-relaxed text-[#9FB1CA]">
                {item.description}
              </p>
            </button>
          );
        })}
      </div>

      <div className="relative lg:col-span-7">
        <div
          aria-hidden="true"
          className="absolute inset-x-4 -bottom-2.5 top-3 rounded-2xl border border-[#1B2B48] bg-[#091222]"
        />
        <div className="relative rounded-2xl border border-[#243656] bg-[#0C1628] p-5 shadow-2xl">
          {current.content}
        </div>
      </div>
    </div>
  );
}
