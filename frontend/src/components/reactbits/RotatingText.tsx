"use client";

import { useEffect, useState } from "react";

const TYPE_DELAY_MS = 80;
const HOLD_DELAY_MS = 1800;
const DELETE_DELAY_MS = 45;

type TypewriterPhase = "typing" | "holding" | "deleting";

export interface RotatingTextProps {
  words: string[];
  className?: string;
}

export function RotatingText({ words, className = "" }: RotatingTextProps) {
  const [wordIndex, setWordIndex] = useState(0);
  const [visibleLength, setVisibleLength] = useState(0);
  const [phase, setPhase] = useState<TypewriterPhase>("typing");
  const [reducedMotion, setReducedMotion] = useState(false);
  const currentWord = words[wordIndex] ?? words[0] ?? "";
  const visibleText = currentWord.slice(0, visibleLength);

  useEffect(() => {
    const mediaQuery = window.matchMedia("(prefers-reduced-motion: reduce)");
    const syncMotionPreference = () => setReducedMotion(mediaQuery.matches);

    syncMotionPreference();
    mediaQuery.addEventListener("change", syncMotionPreference);
    return () => mediaQuery.removeEventListener("change", syncMotionPreference);
  }, []);

  useEffect(() => {
    if (words.length === 0) return;

    if (reducedMotion) {
      const timer = window.setTimeout(() => {
        setWordIndex((currentIndex) => (currentIndex + 1) % words.length);
      }, HOLD_DELAY_MS);

      return () => window.clearTimeout(timer);
    }

    if (phase === "typing") {
      const timer = window.setTimeout(() => {
        if (visibleLength + 1 === currentWord.length) {
          setVisibleLength(currentWord.length);
          setPhase("holding");
          return;
        }

        setVisibleLength((length) => length + 1);
      }, TYPE_DELAY_MS);
      return () => window.clearTimeout(timer);
    }

    if (phase === "holding") {
      const timer = window.setTimeout(() => setPhase("deleting"), HOLD_DELAY_MS);
      return () => window.clearTimeout(timer);
    }

    const timer = window.setTimeout(() => {
      if (visibleLength > 1) {
        setVisibleLength((length) => length - 1);
        return;
      }

      setWordIndex((currentIndex) => (currentIndex + 1) % words.length);
      setVisibleLength(0);
      setPhase("typing");
    }, DELETE_DELAY_MS);

    return () => window.clearTimeout(timer);
  }, [currentWord, phase, reducedMotion, visibleLength, words.length]);

  return (
    <span className={`inline-flex max-w-full items-baseline align-bottom ${className}`}>
      <span aria-hidden="true" className="whitespace-nowrap">
        {reducedMotion ? currentWord : visibleText}
        <span className="ml-px inline-block h-[0.95em] w-px translate-y-[0.08em] animate-[orynx-caret-blink_1.1s_steps(1,end)_infinite] bg-[#F59E3F]" />
      </span>
      <span className="sr-only" aria-live="polite" aria-atomic="true">
        {reducedMotion || phase === "holding" ? currentWord : ""}
      </span>
    </span>
  );
}
