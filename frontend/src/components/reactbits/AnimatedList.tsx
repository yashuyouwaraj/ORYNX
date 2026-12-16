"use client";

import type { ReactNode } from "react";

export interface AnimatedListProps {
  children: ReactNode[];
  className?: string;
}

export function AnimatedList({ children, className = "" }: AnimatedListProps) {
  return (
    <div className={`space-y-2 ${className}`}>
      {children.map((child, idx) => (
        <div
          key={idx}
          style={{ animationDelay: `${Math.min(idx, 10) * 40}ms` }}
          className="animate-[orynx-fade-up_280ms_ease-out_both] motion-reduce:animate-none"
        >
          {child}
        </div>
      ))}
    </div>
  );
}
