"use client";

import type { ReactNode } from "react";

export interface GlassIconsProps {
  icon: ReactNode;
  tone?: "amber" | "navy" | "emerald" | "cyan";
  size?: "sm" | "md" | "lg";
  className?: string;
}

const TONE_CLASSES: Record<NonNullable<GlassIconsProps["tone"]>, string> = {
  amber: "border-[#F59E3F]/40 bg-[#F59E3F]/12 text-[#F7B267] shadow-[inset_0_1px_0_rgba(247,178,103,0.2)]",
  navy: "border-[#344D78] bg-[#12203A]/90 text-[#9FB1CA] shadow-[inset_0_1px_0_rgba(159,177,202,0.14)]",
  emerald: "border-emerald-500/35 bg-emerald-500/12 text-emerald-300 shadow-[inset_0_1px_0_rgba(110,231,183,0.2)]",
  cyan: "border-cyan-500/35 bg-cyan-500/12 text-cyan-300 shadow-[inset_0_1px_0_rgba(103,232,249,0.2)]",
};

const SIZE_CLASSES: Record<NonNullable<GlassIconsProps["size"]>, string> = {
  sm: "h-8 w-8 rounded-lg",
  md: "h-10 w-10 rounded-xl",
  lg: "h-12 w-12 rounded-xl",
};

export function GlassIcons({
  icon,
  tone = "amber",
  size = "md",
  className = "",
}: GlassIconsProps) {
  return (
    <span
      className={`inline-flex shrink-0 items-center justify-center border backdrop-blur-sm ${TONE_CLASSES[tone]} ${SIZE_CLASSES[size]} ${className}`}
    >
      {icon}
    </span>
  );
}
