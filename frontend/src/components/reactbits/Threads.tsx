"use client";

import { useEffect, useRef } from "react";

export interface ThreadsProps {
  className?: string;
  lineCount?: number;
}

export function Threads({ className = "", lineCount = 12 }: ThreadsProps) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    const reducedMotion =
      typeof window !== "undefined" &&
      window.matchMedia("(prefers-reduced-motion: reduce)").matches;

    let rafId = 0;
    let inView = true;
    let width = 0;
    let height = 0;

    const resize = () => {
      const parent = canvas.parentElement;
      if (!parent) return;
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      width = parent.clientWidth;
      height = parent.clientHeight;
      canvas.width = Math.max(1, Math.floor(width * dpr));
      canvas.height = Math.max(1, Math.floor(height * dpr));
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    };

    resize();

    const draw = (timeMs: number) => {
      if (!inView && !reducedMotion) {
        rafId = window.requestAnimationFrame(draw);
        return;
      }

      ctx.clearRect(0, 0, width, height);
      const t = reducedMotion ? 1.2 : timeMs * 0.00038;

      for (let i = 0; i < lineCount; i++) {
        const progress = i / Math.max(1, lineCount - 1);
        const isAmber = i % 3 === 1;
        const baseY = height * (0.24 + progress * 0.56);
        const amplitude = 16 + (i % 4) * 9;
        const freq = 0.0022 + progress * 0.0014;
        const phase = t * (0.85 + (i % 3) * 0.25) + i * 0.65;

        ctx.beginPath();
        const step = Math.max(12, Math.floor(width / 48));
        for (let x = 0; x <= width + step; x += step) {
          const y =
            baseY +
            Math.sin(x * freq + phase) * amplitude +
            Math.cos(x * freq * 0.55 - phase * 0.7) * (amplitude * 0.45);
          if (x === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
        }

        const alpha = isAmber
          ? 0.14 + Math.sin(t + i) * 0.03
          : 0.16 + Math.cos(t + i) * 0.03;
        ctx.strokeStyle = isAmber
          ? `rgba(245, 158, 63, ${alpha.toFixed(3)})`
          : `rgba(56, 189, 248, ${alpha.toFixed(3)})`;
        ctx.lineWidth = isAmber ? 1.15 : 1;
        ctx.stroke();
      }

      if (!reducedMotion) {
        rafId = window.requestAnimationFrame(draw);
      }
    };

    const observer = new IntersectionObserver(
      (entries) => {
        inView = entries.some((e) => e.isIntersecting);
      },
      { threshold: 0.01 },
    );
    observer.observe(canvas);
    window.addEventListener("resize", resize);

    draw(0);

    return () => {
      window.cancelAnimationFrame(rafId);
      observer.disconnect();
      window.removeEventListener("resize", resize);
    };
  }, [lineCount]);

  return (
    <canvas
      ref={canvasRef}
      aria-hidden="true"
      className={`pointer-events-none absolute inset-0 h-full w-full ${className}`}
    />
  );
}
