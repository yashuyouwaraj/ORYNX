"use client";

import type { ReactNode } from "react";

export interface MagicBentoProps {
  children: ReactNode;
  className?: string;
}

export function MagicBento({ children, className = "" }: MagicBentoProps) {
  return (
    <div className={`grid grid-cols-1 gap-4 md:grid-cols-6 ${className}`}>
      {children}
    </div>
  );
}
