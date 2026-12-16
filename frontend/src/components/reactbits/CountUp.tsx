"use client";

import { useEffect, useState } from "react";

export interface CountUpProps {
  to: number;
  durationMs?: number;
  className?: string;
  suffix?: string;
}

export function CountUp({
  to,
  durationMs = 650,
  className = "",
  suffix = "",
}: CountUpProps) {
  const [value, setValue] = useState(to);

  useEffect(() => {
    if (!Number.isFinite(to)) return;
    if (typeof window !== "undefined" && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      return;
    }
    let raf = 0;
    const start = performance.now();
    const tick = (now: number) => {
      const progress = Math.min(1, (now - start) / durationMs);
      const eased = 1 - Math.pow(1 - progress, 3);
      setValue(Math.round(to * eased));
      if (progress < 1) {
        raf = window.requestAnimationFrame(tick);
      }
    };
    raf = window.requestAnimationFrame(tick);
    return () => window.cancelAnimationFrame(raf);
  }, [to, durationMs]);

  return (
    <span className={`tabular-nums ${className}`}>
      {value.toLocaleString()}
      {suffix}
    </span>
  );
}
