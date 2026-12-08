"use client";

/* eslint-disable @next/next/no-img-element */

import Link from "next/link";
import { useSyncExternalStore } from "react";

import {
  LANDING_ASSETS,
  LANDING_CTAS,
  LANDING_FEATURES,
} from "@/data/landingContent";
import {
  AUTH_CHANGED_EVENT,
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";

export default function PublicLandingView() {
  const activeToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getActiveAuthToken(getStoredAuthToken()),
    () => null,
  );
  const hasSession = Boolean(activeToken);

  return (
    <div className="relative isolate flex min-h-screen flex-col justify-between overflow-x-clip bg-[#070E1B] text-[#F4F7FB]">
      {/* Standalone navy & amber background artwork */}
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 -z-20 bg-cover bg-[position:62%_center] bg-no-repeat lg:bg-center"
        style={{
          backgroundImage: `url('${LANDING_ASSETS.background}')`,
        }}
      />
      {/* Restrained contrast + atmospheric depth behind hero/dashboard */}
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 -z-10"
        style={{
          background:
            "linear-gradient(90deg, rgba(6,13,26,0.42) 0%, rgba(6,13,26,0.16) 48%, rgba(6,13,26,0.08) 100%), radial-gradient(ellipse 48% 44% at 72% 46%, rgba(30,64,124,0.18) 0%, rgba(245,158,63,0.06) 45%, transparent 74%)",
        }}
      />

      {/* Top Bar */}
      <header className="w-full pt-5 sm:pt-6">
        <div className="mx-auto flex h-16 max-w-[1520px] items-center justify-between px-6 sm:px-10 lg:px-14 xl:px-16">
          <Link
            href="/"
            aria-label="ORYNX Home"
            className="inline-flex items-center focus-visible:outline-none"
          >
            {/* Non-destructive crop of transparent padding around the supplied ORYNX logo */}
            <span className="relative block aspect-[1214/286] h-10 overflow-hidden sm:h-11 lg:h-12">
              <img
                src={LANDING_ASSETS.logo}
                alt="ORYNX"
                className="pointer-events-none absolute max-w-none select-none object-contain"
                style={{
                  width: "178.9%",
                  height: "253.2%",
                  left: "-40.2%",
                  top: "-74.9%",
                }}
              />
            </span>
          </Link>

          <nav
            aria-label="Account navigation"
            className="flex items-center gap-3.5"
          >
            {hasSession ? (
              <Link
                href={LANDING_CTAS.workspaceHref}
                className="cursor-pointer rounded-lg bg-[#F59E3F] px-5 py-2.5 text-sm font-semibold text-[#070E1B] shadow-[0_8px_24px_-8px_rgba(245,158,63,0.45)] transition-colors hover:bg-[#FFA94D]"
              >
                Open Workspace
              </Link>
            ) : (
              <>
                <Link
                  href={LANDING_CTAS.loginHref}
                  className="cursor-pointer rounded-lg border border-[#31466B] bg-[#0D192E]/85 px-5 py-2.5 text-sm font-medium text-[#E9EFF8] transition-colors hover:border-[#4D699B] hover:bg-[#142544]"
                >
                  Login
                </Link>
                <Link
                  href={LANDING_CTAS.registerHref}
                  className="cursor-pointer rounded-lg bg-[#F59E3F] px-5 py-2.5 text-sm font-semibold text-[#070E1B] shadow-[0_8px_24px_-8px_rgba(245,158,63,0.45)] transition-colors hover:bg-[#FFA94D]"
                >
                  Register
                </Link>
              </>
            )}
          </nav>
        </div>
      </header>

      {/* Main Two-Column Hero + Lower Feature Row */}
      <main className="mx-auto flex w-full max-w-[1520px] flex-1 flex-col justify-center px-6 pb-8 pt-6 sm:px-10 lg:px-14 lg:pb-10 lg:pt-8 xl:px-16">
        <div className="grid items-center gap-10 lg:grid-cols-12 lg:gap-10 xl:gap-12">
          {/* Left Copy & CTAs */}
          <div className="space-y-7 lg:col-span-5">
            <h1 className="text-5xl font-bold tracking-[-0.03em] text-[#F4F7FB] sm:text-6xl lg:text-[72px] xl:text-[84px] lg:leading-[1.02]">
              <span className="block">Orchestrate</span>
              <span className="block">Automate</span>
              <span className="block text-[#F59E3F]">Operate</span>
            </h1>

            <p className="max-w-[520px] text-base leading-7 text-[#B2C2D8] sm:text-lg sm:leading-8 lg:text-[19px]">
              A unified platform to design, run, and operate business workflows
              with scheduling, approvals, and observability.
            </p>

            <div className="flex flex-wrap items-center gap-4 pt-1">
              <Link
                href={
                  hasSession
                    ? LANDING_CTAS.workspaceHref
                    : LANDING_CTAS.getStartedHref
                }
                className="inline-flex min-w-[168px] cursor-pointer items-center justify-center rounded-lg bg-[#F59E3F] px-8 py-3.5 text-base font-semibold text-[#070E1B] shadow-[0_12px_30px_-10px_rgba(245,158,63,0.5)] transition-colors hover:bg-[#FFA94D]"
              >
                {hasSession ? "Open Workspace" : "Get Started"}
              </Link>
              <a
                href={LANDING_CTAS.learnMoreHref}
                className="inline-flex min-w-[168px] cursor-pointer items-center justify-center rounded-lg border border-[#3B527C] bg-[#0F1B31]/85 px-8 py-3.5 text-base font-medium text-[#EBF1FA] transition-colors hover:border-[#5674AB] hover:bg-[#162746]"
              >
                Learn More
              </a>
            </div>
          </div>

          {/* Right Tilted Workflow Designer Visual */}
          <div className="relative lg:col-span-7">
            <div className="mx-auto w-full max-w-[920px] lg:[transform:perspective(1600px)_rotateY(-9deg)_rotateX(3deg)_rotateZ(-1deg)] motion-reduce:transform-none">
              <div className="relative aspect-[1383/797] w-full overflow-hidden rounded-[22px] border border-[#344A73] bg-[#091326] shadow-[0_42px_90px_-18px_rgba(0,0,0,0.88),0_0_0_1px_rgba(116,152,214,0.14)]">
                {/* Non-destructive crop of outer transparent-checkerboard padding in the source PNG */}
                <img
                  src={LANDING_ASSETS.dashboard}
                  alt="ORYNX Workflow Designer Dashboard showing Start, Ingest Data, Process, Human Approval, Publish, Notify, and End nodes"
                  className="pointer-events-none absolute max-w-none select-none object-contain"
                  style={{
                    width: "111.4%",
                    height: "129.0%",
                    left: "-5.7%",
                    top: "-13.4%",
                  }}
                />
              </div>
            </div>
          </div>
        </div>

        {/* Lower Four Feature Cards */}
        <section
          id="features"
          aria-label="Core platform capabilities"
          className="mt-10 scroll-mt-8 lg:mt-12"
        >
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4 lg:gap-5">
            {LANDING_FEATURES.map((tile) => (
              <div
                key={tile.id}
                className="flex items-center gap-4 rounded-xl border border-[#283B5E] bg-[#0C172B]/95 p-5 shadow-[0_12px_28px_-14px_rgba(0,0,0,0.75)] transition-colors hover:border-[#466396] hover:bg-[#101F39] lg:p-6"
              >
                <div className="h-14 w-14 shrink-0 overflow-hidden rounded-xl border border-[#324973] bg-[#13223D]">
                  <img
                    src={tile.iconSrc}
                    alt={tile.iconAlt}
                    className="h-full w-full object-cover"
                  />
                </div>
                <div className="min-w-0">
                  <h2 className="text-base font-semibold tracking-tight text-[#F4F7FB]">
                    {tile.title}
                  </h2>
                  <p className="mt-1 text-sm leading-5 text-[#9BB0CC]">
                    {tile.description}
                  </p>
                </div>
              </div>
            ))}
          </div>
        </section>
      </main>
    </div>
  );
}
