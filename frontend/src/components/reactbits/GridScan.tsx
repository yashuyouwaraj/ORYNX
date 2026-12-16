"use client";

export interface GridScanProps {
  className?: string;
}

export function GridScan({ className = "" }: GridScanProps) {
  return (
    <div
      aria-hidden="true"
      className={`pointer-events-none absolute inset-x-0 bottom-0 h-44 overflow-hidden ${className}`}
    >
      {/* Perspective technical grid fading smoothly into the next section */}
      <div
        className="absolute inset-0 opacity-45"
        style={{
          backgroundImage:
            "linear-gradient(to right, rgba(56, 189, 248, 0.14) 1px, transparent 1px), linear-gradient(to bottom, rgba(56, 189, 248, 0.12) 1px, transparent 1px)",
          backgroundSize: "48px 36px",
          transform: "perspective(520px) rotateX(58deg) scale(1.35)",
          transformOrigin: "bottom center",
          maskImage:
            "linear-gradient(to bottom, transparent 0%, rgba(0,0,0,0.75) 45%, rgba(0,0,0,0.95) 85%, transparent 100%)",
          WebkitMaskImage:
            "linear-gradient(to bottom, transparent 0%, rgba(0,0,0,0.75) 45%, rgba(0,0,0,0.95) 85%, transparent 100%)",
        }}
      />
      {/* Subtle amber horizon scan glow */}
      <div
        className="absolute inset-x-0 bottom-0 h-20 opacity-60"
        style={{
          background:
            "radial-gradient(60% 100% at 50% 100%, rgba(245, 158, 63, 0.14) 0%, rgba(56, 189, 248, 0.08) 45%, transparent 100%)",
        }}
      />
    </div>
  );
}
