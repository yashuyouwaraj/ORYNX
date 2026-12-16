"use client";

import { useEffect, useRef } from "react";

export interface ParticlesProps {
  className?: string;
  count?: number;
}

interface ParticleNode {
  x: number;
  y: number;
  vx: number;
  vy: number;
  radius: number;
  amber: boolean;
  phase: number;
}

export function Particles({ className = "", count = 42 }: ParticlesProps) {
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

    // Deterministic pseudo-random seeding so initial layout is stable
    const nodes: ParticleNode[] = Array.from({ length: count }, (_, i) => {
      const s1 = Math.sin(i * 12.9898) * 43758.5453;
      const s2 = Math.sin(i * 78.233) * 43758.5453;
      const r1 = s1 - Math.floor(s1);
      const r2 = s2 - Math.floor(s2);
      return {
        x: r1 * Math.max(width, 320),
        y: r2 * Math.max(height, 320),
        vx: (r1 - 0.5) * 0.22,
        vy: (r2 - 0.5) * 0.16,
        radius: i % 5 === 0 ? 2.2 : 1.3,
        amber: i % 3 === 0,
        phase: i * 0.7,
      };
    });

    const draw = (timeMs: number) => {
      if (!inView && !reducedMotion) {
        rafId = window.requestAnimationFrame(draw);
        return;
      }

      ctx.clearRect(0, 0, width, height);
      const t = timeMs * 0.0012;

      for (let i = 0; i < nodes.length; i++) {
        const n = nodes[i];
        if (!reducedMotion) {
          n.x += n.vx;
          n.y += n.vy;
          if (n.x < 0) n.x = width;
          if (n.x > width) n.x = 0;
          if (n.y < 0) n.y = height;
          if (n.y > height) n.y = 0;
        }

        const pulse = reducedMotion ? 0.65 : 0.45 + Math.sin(t + n.phase) * 0.28;
        ctx.beginPath();
        ctx.arc(n.x, n.y, n.radius, 0, Math.PI * 2);
        ctx.fillStyle = n.amber
          ? `rgba(247, 178, 103, ${pulse.toFixed(3)})`
          : `rgba(96, 165, 250, ${pulse.toFixed(3)})`;
        ctx.fill();

        if (n.radius > 1.8) {
          ctx.beginPath();
          ctx.arc(n.x, n.y, n.radius * 3.2, 0, Math.PI * 2);
          ctx.fillStyle = n.amber
            ? `rgba(245, 158, 63, ${(pulse * 0.16).toFixed(3)})`
            : `rgba(56, 189, 248, ${(pulse * 0.16).toFixed(3)})`;
          ctx.fill();
        }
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
  }, [count]);

  return (
    <canvas
      ref={canvasRef}
      aria-hidden="true"
      className={`pointer-events-none absolute inset-0 h-full w-full ${className}`}
    />
  );
}
