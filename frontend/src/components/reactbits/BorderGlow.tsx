"use client";

import type { ReactNode } from "react";

export interface BorderGlowProps {
  children: ReactNode;
  className?: string;
  active?: boolean;
  glowColor?: string;
}

export function BorderGlow({
  children,
  className = "",
  active = false,
  glowColor = "rgba(245, 158, 63, 0.35)",
}: BorderGlowProps) {
  return (
    <div
      className={`relative rounded-xl border transition-all duration-200 ${
        active
          ? "border-[#F59E3F]/70 shadow-[0_0_24px_rgba(245,158,63,0.16)]"
          : "border-[#243656] hover:border-[#F59E3F]/45"
      } ${className}`}
      style={
        active
          ? { boxShadow: `0 0 22px ${glowColor}` }
          : undefined
      }
    >
      {children}
    </div>
  );
}
