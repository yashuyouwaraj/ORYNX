"use client";

import type { ReactNode } from "react";

export interface StarBorderProps {
  children: ReactNode;
  className?: string;
}

export function StarBorder({ children, className = "" }: StarBorderProps) {
  return (
    <div
      className={`relative rounded-xl border border-[#F59E3F]/35 bg-[#0C1628] shadow-[0_0_0_1px_rgba(245,158,63,0.1)] ${className}`}
    >
      {children}
    </div>
  );
}
