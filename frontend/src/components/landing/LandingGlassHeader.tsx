"use client";

/* eslint-disable @next/next/no-img-element */

import Link from "next/link";
import { ArrowRight, Menu, X } from "lucide-react";
import { useEffect, useState } from "react";

import GlassSurface from "@/components/GlassSurface";

const NAV_LINKS = [
  { id: "product", label: "Product", href: "#product" },
  { id: "integrations", label: "Integrations", href: "#integrations" },
  { id: "reliability", label: "Reliability", href: "#reliability" },
] as const;

export function LandingGlassHeader() {
  const [scrolled, setScrolled] = useState(false);
  const [activeSection, setActiveSection] = useState<string>("");
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [reducedMotion, setReducedMotion] = useState(false);

  useEffect(() => {
    const onScroll = () => setScrolled(window.scrollY > 16);
    onScroll();
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, []);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const mq = window.matchMedia("(prefers-reduced-motion: reduce)");
    const syncMotion = () => setReducedMotion(mq.matches);
    syncMotion();
    mq.addEventListener("change", syncMotion);
    return () => mq.removeEventListener("change", syncMotion);
  }, []);

  useEffect(() => {
    if (typeof IntersectionObserver === "undefined") return;
    const sections = NAV_LINKS.map((item) => document.getElementById(item.id)).filter(
      (el): el is HTMLElement => Boolean(el),
    );
    if (!sections.length) return;

    const observer = new IntersectionObserver(
      (entries) => {
        const visible = entries
          .filter((entry) => entry.isIntersecting)
          .sort((a, b) => b.intersectionRatio - a.intersectionRatio);
        if (visible[0]?.target?.id) {
          setActiveSection(visible[0].target.id);
        }
      },
      { rootMargin: "-25% 0px -55% 0px", threshold: [0.1, 0.35, 0.6] },
    );

    sections.forEach((section) => observer.observe(section));
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") setMobileMenuOpen(false);
    };
    const onResize = () => {
      if (window.innerWidth >= 768) setMobileMenuOpen(false);
    };
    window.addEventListener("keydown", onKeyDown);
    window.addEventListener("resize", onResize, { passive: true });
    return () => {
      window.removeEventListener("keydown", onKeyDown);
      window.removeEventListener("resize", onResize);
    };
  }, []);

  return (
    <>
      <header className="fixed inset-x-0 top-0 z-40 px-3 pt-3 sm:px-6">
      <div className="mx-auto w-full max-w-7xl">
        <GlassSurface
          width="100%"
          height={72}
          borderRadius={22}
          brightness={scrolled ? 36 : 42}
          opacity={scrolled ? 0.78 : 0.7}
          blur={scrolled ? 17 : 14}
          displace={reducedMotion ? 0 : 1.5}
          backgroundOpacity={scrolled ? 0.14 : 0.09}
          saturation={1.15}
          refraction={!reducedMotion}
          renderer="auto"
          className={`transition-all duration-300 ${
            scrolled
              ? "border border-[#D9B36C]/30 bg-[#080F1D]/74 shadow-[inset_0_1px_0_rgba(241,245,250,0.08),0_14px_38px_rgba(4,9,20,0.62)]"
              : "border border-[#344D78]/55 bg-[#080F1D]/52 shadow-[inset_0_1px_0_rgba(241,245,250,0.08),0_10px_30px_rgba(4,9,20,0.44)]"
          }`}
          style={{ colorScheme: "dark" }}
        >
          <div className="flex h-full w-full items-center justify-between gap-3 px-2 sm:px-3">
            {/* Left: Official ORYNX icon, wordmark, and compact descriptor */}
            <Link
              href="/"
              className="flex min-w-0 items-center gap-2.5 rounded-lg focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#D9B36C]/70"
            >
              <img
                src="/assets/Neon%20Oryx%20Orbital%20App%20Icon.png"
                alt="ORYNX"
                className="h-8 w-8 shrink-0 rounded-lg object-contain"
              />
              <div className="flex min-w-0 items-center gap-2">
                <span className="text-sm font-semibold tracking-tight text-[#F1F5FA]">
                  OrynX
                </span>
                <span className="hidden rounded border border-[#243656]/80 bg-[#0C1628]/75 px-1.5 py-0.5 font-mono text-[10px] text-[#9FB1CA] sm:inline-block">
                  AUTOMATION PLATFORM
                </span>
              </div>
            </Link>

            {/* Center: Section Navigation */}
            <nav
              aria-label="Landing sections"
              className="hidden items-center gap-1 rounded-full border border-[#243656]/75 bg-[#0C1628]/65 px-1.5 py-1 backdrop-blur-md md:inline-flex"
            >
              {NAV_LINKS.map((item) => {
                const isActive = activeSection === item.id;
                return (
                  <a
                    key={item.href}
                    href={item.href}
                    onClick={() => setActiveSection(item.id)}
                    aria-current={isActive ? "true" : undefined}
                    className={`rounded-full border px-3.5 py-1 text-xs font-medium transition-all duration-200 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#D9B36C]/70 ${
                      isActive
                        ? "border-[#D9B36C]/35 bg-[#D9B36C]/14 text-[#F1F5FA] shadow-[0_0_14px_rgba(217,179,108,0.16)]"
                        : "border-transparent text-[#9FB1CA] hover:border-[#D9B36C]/20 hover:bg-[#D9B36C]/10 hover:text-[#F1F5FA] hover:shadow-[0_0_14px_rgba(217,179,108,0.12)]"
                    }`}
                  >
                    {item.label}
                  </a>
                );
              })}
            </nav>

            {/* Right: Auth & Control Plane Actions + Mobile Toggle */}
            <div className="flex shrink-0 items-center gap-2">
              <Link
                href="/login"
                className="hidden rounded-lg px-3 py-1.5 text-xs font-medium text-[#9FB1CA] transition-colors hover:bg-[#12203A]/70 hover:text-[#F1F5FA] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#D9B36C]/70 sm:inline-flex"
              >
                Sign in
              </Link>
              <Link
                href="/workspace"
                className="inline-flex items-center gap-1.5 rounded-xl border border-[#D9B36C]/50 bg-[#D9B36C] px-3 py-1.5 text-xs font-semibold text-[#080F1D] shadow-[0_0_18px_rgba(217,179,108,0.22)] transition-all hover:bg-[#E4C282] hover:shadow-[0_0_26px_rgba(217,179,108,0.36)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#F59E3F] sm:px-3.5"
              >
                <span className="hidden sm:inline">Open </span>Control Plane
                <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
              </Link>

              <button
                type="button"
                aria-expanded={mobileMenuOpen}
                aria-controls="landing-mobile-nav"
                aria-label={mobileMenuOpen ? "Close navigation menu" : "Open navigation menu"}
                onClick={() => setMobileMenuOpen((prev) => !prev)}
                className="inline-flex h-9 w-9 items-center justify-center rounded-xl border border-[#243656] bg-[#0C1628]/80 text-[#F1F5FA] transition-colors hover:border-[#D9B36C]/40 hover:text-[#D9B36C] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#D9B36C]/70 md:hidden"
              >
                {mobileMenuOpen ? (
                  <X className="h-4 w-4" aria-hidden="true" />
                ) : (
                  <Menu className="h-4 w-4" aria-hidden="true" />
                )}
              </button>
            </div>
          </div>
        </GlassSurface>

        {/* Mobile Floating Navigation Panel */}
        {mobileMenuOpen && (
          <nav
            id="landing-mobile-nav"
            aria-label="Mobile navigation"
            className="mt-2 rounded-2xl border border-[#D9B36C]/25 bg-[#080F1D]/92 p-3 shadow-[0_18px_42px_rgba(4,9,20,0.75)] backdrop-blur-xl md:hidden"
          >
            <div className="flex flex-col gap-1">
              {NAV_LINKS.map((item) => {
                const isActive = activeSection === item.id;
                return (
                  <a
                    key={item.href}
                    href={item.href}
                    onClick={() => {
                      setActiveSection(item.id);
                      setMobileMenuOpen(false);
                    }}
                    className={`rounded-xl px-3.5 py-2.5 text-sm font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#D9B36C]/70 ${
                      isActive
                        ? "bg-[#D9B36C]/15 text-[#F1F5FA]"
                        : "text-[#9FB1CA] hover:bg-[#12203A]/80 hover:text-[#F1F5FA]"
                    }`}
                  >
                    {item.label}
                  </a>
                );
              })}
            </div>
            <div className="mt-2.5 flex items-center gap-2 border-t border-[#1B2B48] pt-2.5">
              <Link
                href="/login"
                onClick={() => setMobileMenuOpen(false)}
                className="flex-1 rounded-xl border border-[#243656] bg-[#0C1628]/80 px-3 py-2 text-center text-xs font-medium text-[#F1F5FA] transition-colors hover:border-[#D9B36C]/40"
              >
                Sign in
              </Link>
              <Link
                href="/workspace"
                onClick={() => setMobileMenuOpen(false)}
                className="flex-1 rounded-xl bg-[#D9B36C] px-3 py-2 text-center text-xs font-semibold text-[#080F1D] transition-colors hover:bg-[#E4C282]"
              >
                Open Control Plane
              </Link>
            </div>
          </nav>
        )}
      </div>
      </header>
      <div aria-hidden="true" className="h-[84px]" />
    </>
  );
}
