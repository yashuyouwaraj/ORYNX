"use client";

import { memo, useEffect, useState } from "react";
import PatternWaves from "@/components/PatternWaves";

export const LandingPatternWavesBackground = memo(
  function LandingPatternWavesBackground() {
    const [reducedMotion, setReducedMotion] = useState(false);
    const [isMobile, setIsMobile] = useState(false);

    useEffect(() => {
      if (typeof window === "undefined") return;

      const motionQuery = window.matchMedia("(prefers-reduced-motion: reduce)");
      const mobileQuery = window.matchMedia("(max-width: 767px)");

      const sync = () => {
        setReducedMotion(motionQuery.matches);
        setIsMobile(mobileQuery.matches);
      };
      sync();

      motionQuery.addEventListener("change", sync);
      mobileQuery.addEventListener("change", sync);
      return () => {
        motionQuery.removeEventListener("change", sync);
        mobileQuery.removeEventListener("change", sync);
      };
    }, []);

    return (
      <div
        aria-hidden="true"
        className="pointer-events-none fixed inset-0 z-0 overflow-hidden bg-[#070E1B]"
      >
        {reducedMotion ? (
          <div
            className="h-full w-full"
            style={{
              background:
                "radial-gradient(60% 45% at 75% 22%, rgba(245, 158, 63, 0.12) 0%, transparent 70%), radial-gradient(55% 50% at 20% 18%, rgba(56, 128, 216, 0.14) 0%, transparent 72%), #070E1B",
            }}
          />
        ) : (
          <PatternWaves
            preset="silk"
            pattern="dot"
            wave="silk"
            color="#5587C9"
            backgroundColor="#070E1B"
            spacing={isMobile ? 12 : 9}
            markSize={isMobile ? 0.85 : 0.92}
            depth={0.92}
            light={28}
            shine={0.78}
            contrast={1.18}
            speed={0.28}
            scale={isMobile ? 1.15 : 1}
            direction={22}
            opacity={0.72}
            fade="edges"
            fadeSize={0.22}
            interactive={false}
            intro={true}
            paused={false}
            className="h-full w-full"
          />
        )}

        {/* Subtle warm amber atmospheric balance without overpowering the navy wave field */}
        <div
          className="pointer-events-none absolute inset-0"
          style={{
            background:
              "radial-gradient(45% 40% at 78% 24%, rgba(245, 158, 63, 0.08) 0%, transparent 72%)",
          }}
        />
      </div>
    );
  },
);
