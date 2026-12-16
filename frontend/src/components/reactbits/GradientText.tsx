"use client";

import type { ReactNode } from "react";

export interface GradientTextProps {
  children: ReactNode;
  className?: string;
}

export function GradientText({ children, className = "" }: GradientTextProps) {
  return (
    <span
      className={`bg-gradient-to-r from-[#F59E3F] via-[#FCD38D] to-[#7AA8F0] bg-clip-text text-transparent ${className}`}
    >
      {children}
    </span>
  );
}
