"use client";

export interface BeamsProps {
  className?: string;
}

export function Beams({ className = "" }: BeamsProps) {
  return (
    <div
      aria-hidden="true"
      className={`pointer-events-none absolute inset-0 overflow-hidden ${className}`}
    >
      <div
        className="absolute -top-32 left-1/4 h-[520px] w-56 -rotate-[24deg] opacity-25 blur-3xl"
        style={{
          background:
            "linear-gradient(180deg, rgba(245,158,63,0.28) 0%, rgba(52,77,120,0.12) 60%, transparent 100%)",
        }}
      />
      <div
        className="absolute -top-24 right-1/4 h-[480px] w-48 -rotate-[24deg] opacity-20 blur-3xl"
        style={{
          background:
            "linear-gradient(180deg, rgba(56,189,248,0.18) 0%, rgba(24,41,72,0.12) 65%, transparent 100%)",
        }}
      />
    </div>
  );
}
