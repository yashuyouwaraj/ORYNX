"use client";

import gsap from "gsap";
import { orynxTokens } from "../theme/tokens.ts";

/**
 * Checks whether the user prefers reduced motion via CSS media query.
 * Safe in SSR environments (returns true if window is unavailable).
 */
export function prefersReducedMotion(): boolean {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
    return true;
  }
  return window.matchMedia("(prefers-reduced-motion: reduce)").matches;
}

/**
 * Runs a subtle staggered entrance animation for workspace sections/panels.
 * Animates only transform (y) and opacity, and cleans up automatically via gsap.context().
 */
export function animateEntranceStagger(
  container: HTMLElement | null,
  selector = "[data-animate='stagger']",
): () => void {
  if (!container || prefersReducedMotion()) {
    return () => {};
  }

  const ctx = gsap.context(() => {
    const targets = container.querySelectorAll(selector);
    if (targets.length === 0) return;

    gsap.fromTo(
      targets,
      { opacity: 0, y: 8 },
      {
        opacity: 1,
        y: 0,
        duration: orynxTokens.motion.durationNormal,
        stagger: 0.04,
        ease: orynxTokens.motion.easeOut,
        clearProps: "transform,opacity",
      },
    );
  }, container);

  return () => ctx.revert();
}

/**
 * Animates modal/command-palette surface entrance with restrained scale + opacity.
 */
export function animateOverlayReveal(element: HTMLElement | null): () => void {
  if (!element || prefersReducedMotion()) {
    return () => {};
  }

  const ctx = gsap.context(() => {
    gsap.fromTo(
      element,
      { opacity: 0, scale: 0.985, y: -4 },
      {
        opacity: 1,
        scale: 1,
        y: 0,
        duration: orynxTokens.motion.durationFast,
        ease: orynxTokens.motion.easeOut,
        clearProps: "transform,opacity",
      },
    );
  }, element);

  return () => ctx.revert();
}
