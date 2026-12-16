"use client";

import { memo, useEffect, useState } from "react";
import HoloMosaic from "@/components/HoloMosaic";

export const LandingHoloMosaicBackground = memo(
  function LandingHoloMosaicBackground() {
    const [reducedMotion, setReducedMotion] = useState(false);
    const [viewportTier, setViewportTier] = useState<"desktop" | "tablet" | "mobile">("desktop");

    useEffect(() => {
      if (typeof window === "undefined") return;

      const motionQuery = window.matchMedia("(prefers-reduced-motion: reduce)");
      const mobileQuery = window.matchMedia("(max-width: 767px)");
      const tabletQuery = window.matchMedia("(max-width: 1024px)");

      const sync = () => {
        setReducedMotion(motionQuery.matches);
        if (mobileQuery.matches) {
          setViewportTier("mobile");
        } else if (tabletQuery.matches) {
          setViewportTier("tablet");
        } else {
          setViewportTier("desktop");
        }
      };
      sync();

      motionQuery.addEventListener("change", sync);
      mobileQuery.addEventListener("change", sync);
      tabletQuery.addEventListener("change", sync);
      return () => {
        motionQuery.removeEventListener("change", sync);
        mobileQuery.removeEventListener("change", sync);
        tabletQuery.removeEventListener("change", sync);
      };
    }, []);

    const isMobile = viewportTier === "mobile";
    const isTablet = viewportTier === "tablet";

    return (
      <div
        aria-hidden="true"
        className="pointer-events-none fixed inset-0 z-0 overflow-hidden bg-[#080F1D]"
      >
        {reducedMotion ? (
          <div
            className="h-full w-full"
            style={{
              background:
                "radial-gradient(58% 46% at 76% 24%, rgba(217, 179, 108, 0.14) 0%, transparent 72%), radial-gradient(50% 45% at 20% 20%, rgba(38, 59, 92, 0.24) 0%, transparent 70%), #080F1D",
            }}
          />
        ) : (
          <HoloMosaic
            color="#080F1D"
            metalColor="#D9B36C"
            spectrum="warm"
            filter="none"
            filterSize={1}
            tileSize={isMobile ? 1.18 : 1}
            gap={0.055}
            roundness={0.2}
            bevel={0.38}
            rotation={0}
            scatter={0.18}
            tilt={0.22}
            swirl={1.0}
            ripple={0.42}
            bands={1.15}
            softness={0.65}
            intensity={isMobile ? 0.56 : isTablet ? 0.64 : 0.72}
            saturation={0.28}
            glitter={0.18}
            sheen={0.42}
            grain={0.035}
            speed={isMobile ? 0.16 : 0.22}
            variation={0}
            fade={0.18}
            opacity={isMobile ? 0.42 : 0.5}
            mouseInteraction={true}
            mouseStrength={0.6}
            mouseRadius={0.22}
            flipOnClick={true}
            intro={true}
            lightMode={false}
            paused={false}
            dpr={isMobile ? 1 : isTablet ? 1.25 : undefined}
            className="h-full w-full"
          />
        )}
      </div>
    );
  },
);
