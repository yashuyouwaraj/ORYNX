"use client";

import { useEffect, useState } from "react";

const CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-";

export interface DecryptedTextProps {
  text: string;
  className?: string;
}

export function DecryptedText({ text, className = "" }: DecryptedTextProps) {
  const [display, setDisplay] = useState(text);

  useEffect(() => {
    if (typeof window !== "undefined" && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      return;
    }
    let frame = 0;
    const totalFrames = Math.min(18, Math.max(8, text.length));
    const timer = window.setInterval(() => {
      frame++;
      const revealed = Math.floor((frame / totalFrames) * text.length);
      const next = text
        .split("")
        .map((ch, idx) => {
          if (ch === " " || idx < revealed) return ch;
          return CHARS[(idx + frame * 3) % CHARS.length];
        })
        .join("");
      setDisplay(next);
      if (frame >= totalFrames) {
        setDisplay(text);
        window.clearInterval(timer);
      }
    }, 28);
    return () => window.clearInterval(timer);
  }, [text]);

  return <span className={className}>{display}</span>;
}
