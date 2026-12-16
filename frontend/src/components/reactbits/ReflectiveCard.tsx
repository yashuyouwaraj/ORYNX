"use client";

import type { ReactNode } from "react";

export interface ReflectiveCardProps {
  children: ReactNode;
  className?: string;
}

export function ReflectiveCard({ children, className = "" }: ReflectiveCardProps) {
  return (
    <div
      className={`relative overflow-hidden rounded-xl border border-[#243656] bg-gradient-to-b from-[#12203A]/95 via-[#0C1628] to-[#091222] p-5 shadow-[inset_0_1px_0_rgba(241,245,250,0.07)] ${className}`}
    >
      {children}
    </div>
  );
}
