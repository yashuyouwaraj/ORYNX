"use client";

import { memo, useEffect, useState } from "react";

import Particles from "@/components/Particles";

const PARTICLE_COLORS = ["#D9B36C", "#7896C4", "#C6CEDB"];

type ViewportTier = "mobile" | "tablet" | "desktop";

function getViewportTier(width: number): ViewportTier {
  if (width < 768) return "mobile";
  if (width < 1024) return "tablet";
  return "desktop";
}

function AuthParticlesBackgroundInner() {
  const [reducedMotion, setReducedMotion] = useState(false);
  const [tier, setTier] = useState<ViewportTier>("desktop");

  useEffect(() => {
    if (typeof window === "undefined") return;
    const mq = window.matchMedia("(prefers-reduced-motion: reduce)");
    const syncMotion = () => setReducedMotion(mq.matches);
    const syncTier = () => setTier(getViewportTier(window.innerWidth));

    syncMotion();
    syncTier();

    mq.addEventListener("change", syncMotion);
    window.addEventListener("resize", syncTier, { passive: true });
    return () => {
      mq.removeEventListener("change", syncMotion);
      window.removeEventListener("resize", syncTier);
    };
  }, []);

  const isMobile = tier === "mobile";
  const isTablet = tier === "tablet";

  const particleCount = isMobile ? 48 : isTablet ? 82 : 128;
  const connectionDistance = isMobile ? 85 : isTablet ? 95 : 105;
  const hoverRadius = isMobile ? 110 : 150;

  return (
    <div
      aria-hidden="true"
      className="pointer-events-none absolute inset-0 z-0 overflow-hidden bg-[#080F1D]"
    >
      {reducedMotion ? (
        <div
          className="h-full w-full"
          style={{
            background:
              "radial-gradient(56% 48% at 50% 48%, rgba(217, 179, 108, 0.10) 0%, rgba(120, 150, 196, 0.11) 42%, rgba(8, 15, 29, 0.96) 100%), #080F1D",
          }}
        />
      ) : (
        <Particles
          particleCount={particleCount}
          particleSpread={9}
          speed={0.12}
          particleColors={PARTICLE_COLORS}
          particleBaseSize={130}
          shape="circle"
          glow={0.68}
          twinkle={0.32}
          connections={true}
          connectionDistance={connectionDistance}
          drift="none"
          moveParticlesOnHover={!isMobile}
          hoverEffect="attract"
          particleHoverFactor={0.65}
          hoverRadius={hoverRadius}
          clickBurst={true}
          alphaParticles={true}
          depthOfField={0.25}
          intro={true}
          opacity={0.9}
          lightMode={false}
          className="h-full w-full"
        />
      )}

      {/* Subtle centered champagne-gold & muted-blue ambient wash behind the glass card */}
      <div
        className="absolute inset-0"
        style={{
          background:
            "radial-gradient(56% 46% at 50% 50%, rgba(217, 179, 108, 0.08) 0%, rgba(120, 150, 196, 0.06) 40%, rgba(8, 15, 29, 0.14) 100%)",
        }}
      />
    </div>
  );
}

const AuthParticlesBackground = memo(AuthParticlesBackgroundInner);
export default AuthParticlesBackground;
