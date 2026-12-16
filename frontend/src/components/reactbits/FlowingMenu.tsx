"use client";

import Link from "next/link";
import { ArrowUpRight } from "lucide-react";

export interface FlowingMenuItem {
  label: string;
  meta: string;
  href: string;
}

export interface FlowingMenuProps {
  items: FlowingMenuItem[];
  className?: string;
}

export function FlowingMenu({ items, className = "" }: FlowingMenuProps) {
  return (
    <div className={`divide-y divide-[#1B2B48] rounded-xl border border-[#243656] bg-[#0C1628] ${className}`}>
      {items.map((item) => (
        <Link
          key={item.href + item.label}
          href={item.href}
          className="group flex items-center justify-between gap-4 px-5 py-3.5 transition-colors hover:bg-[#12203A]"
        >
          <div className="min-w-0">
            <span className="block text-sm font-medium text-[#F1F5FA] transition-transform duration-200 group-hover:translate-x-1">
              {item.label}
            </span>
          </div>
          <div className="flex items-center gap-3">
            <span className="font-mono text-[11px] text-[#7489A8] group-hover:text-[#F7B267]">
              {item.meta}
            </span>
            <ArrowUpRight
              className="h-4 w-4 text-[#7489A8] transition-transform duration-200 group-hover:-translate-y-0.5 group-hover:translate-x-0.5 group-hover:text-[#F59E3F]"
              aria-hidden="true"
            />
          </div>
        </Link>
      ))}
    </div>
  );
}
