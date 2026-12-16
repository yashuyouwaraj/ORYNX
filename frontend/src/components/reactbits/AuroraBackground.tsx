"use client";

import type { ReactNode } from "react";

export interface AuroraBackgroundProps {
  children?: ReactNode;
  className?: string;
}

export function AuroraBackground({ children, className = "" }: AuroraBackgroundProps) {
  return (
    <div className={`relative overflow-hidden ${className}`}>
      <div aria-hidden="true" className="pointer-events-none absolute inset-0 -z-10">
        <div
          className="absolute -left-24 -top-28 h-[420px] w-[620px] rounded-full opacity-30 blur-[110px]"
          style={{
            background: "radial-gradient(circle, rgba(37,99,235,0.45) 0%, rgba(12,22,40,0) 70%)",
          }}
        />
        <div
          className="absolute right-[-10%] top-[10%] h-[380px] w-[540px] rounded-full opacity-25 blur-[120px]"
          style={{
            background: "radial-gradient(circle, rgba(245,158,63,0.42) 0%, rgba(7,14,27,0) 72%)",
          }}
        />
        <div
          className="absolute inset-0 opacity-[0.07]"
          style={{
            backgroundImage:
              "linear-gradient(to right, #344d78 1px, transparent 1px), linear-gradient(to bottom, #344d78 1px, transparent 1px)",
            backgroundSize: "44px 44px",
          }}
        />
      </div>
      {children}
    </div>
  );
}
