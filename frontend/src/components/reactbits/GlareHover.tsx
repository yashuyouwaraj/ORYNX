"use client";

import type { ReactNode } from "react";

export interface GlareHoverProps {
  children: ReactNode;
  className?: string;
}

export function GlareHover({ children, className = "" }: GlareHoverProps) {
  return (
    <div className={`group relative overflow-hidden ${className}`}>
      <div
        aria-hidden="true"
        className="pointer-events-none absolute -inset-y-full -left-1/2 w-1/2 -rotate-12 bg-gradient-to-r from-transparent via-white/[0.06] to-transparent opacity-0 transition-all duration-700 group-hover:left-[120%] group-hover:opacity-100"
      />
      {children}
    </div>
  );
}
