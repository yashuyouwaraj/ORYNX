"use client";

import { useEffect, useState } from "react";

export interface RotatingTextProps {
  words: string[];
  intervalMs?: number;
  className?: string;
}

export function RotatingText({
  words,
  intervalMs = 2600,
  className = "",
}: RotatingTextProps) {
  const [index, setIndex] = useState(0);

  useEffect(() => {
    if (words.length <= 1) return;
    if (typeof window !== "undefined" && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      return;
    }
    const timer = window.setInterval(() => {
      setIndex((prev) => (prev + 1) % words.length);
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [words, intervalMs]);

  return (
    <span
      key={index}
      className={`inline-block animate-[orynx-fade-up_320ms_cubic-bezier(0.22,1,0.36,1)] motion-reduce:animate-none ${className}`}
    >
      {words[index] ?? words[0] ?? ""}
    </span>
  );
}
