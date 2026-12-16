"use client";

import { useEffect, useState, type ReactNode } from "react";

export interface AnimatedContentProps {
  children: ReactNode;
  delayMs?: number;
  className?: string;
}

export function AnimatedContent({
  children,
  delayMs = 0,
  className = "",
}: AnimatedContentProps) {
  const [shown, setShown] = useState(false);

  useEffect(() => {
    const t = window.setTimeout(() => setShown(true), delayMs);
    return () => window.clearTimeout(t);
  }, [delayMs]);

  return (
    <div
      className={`transition-all duration-500 ease-out motion-reduce:transition-none ${
        shown ? "translate-y-0 opacity-100" : "translate-y-2 opacity-0"
      } ${className}`}
    >
      {children}
    </div>
  );
}
