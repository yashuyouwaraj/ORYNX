"use client";

import { useEffect, useState } from "react";

export interface BlurTextProps {
  text: string;
  className?: string;
  delayMs?: number;
}

export function BlurText({ text, className = "", delayMs = 45 }: BlurTextProps) {
  const [visible, setVisible] = useState(false);

  useEffect(() => {
    const id = window.requestAnimationFrame(() => setVisible(true));
    return () => window.cancelAnimationFrame(id);
  }, []);

  const words = text.split(" ");

  return (
    <span className={`inline-flex flex-wrap gap-x-[0.26em] ${className}`}>
      {words.map((word, idx) => (
        <span
          key={`${word}-${idx}`}
          style={{
            transitionDelay: `${idx * delayMs}ms`,
          }}
          className={`inline-block transition-all duration-500 ease-out motion-reduce:transition-none ${
            visible ? "translate-y-0 opacity-100 blur-0" : "translate-y-2 opacity-0 blur-[6px]"
          }`}
        >
          {word}
        </span>
      ))}
    </span>
  );
}
