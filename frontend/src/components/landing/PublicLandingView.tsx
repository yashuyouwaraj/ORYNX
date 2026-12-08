"use client";

import Link from "next/link";
import {
  Activity,
  ArrowRight,
  CalendarClock,
  GitBranch,
  KeyRound,
  Layers,
  Server,
  ShieldCheck,
  Terminal,
  UserCheck,
  Webhook,
} from "lucide-react";

const CAPABILITIES = [
  {
    icon: GitBranch,
    title: "Visual DAG Workflow Builder",
    description:
      "Author multi-step DAGs with HTTP_CALL, TRANSFORM, HUMAN_WAIT, ECHO, and NOOP tasks, conditional branching, and immutable workflow versions.",
  },
  {
    icon: CalendarClock,
    title: "Durable Cron & One-Shot Scheduling",
    description:
      "PostgreSQL FOR UPDATE SKIP LOCKED leasing, timezone-aware cron previews, missed-fire policies, concurrency guards, and UTC one-shot dispatch.",
  },
  {
    icon: UserCheck,
    title: "Human-in-the-Loop Approvals",
    description:
      "Pause executions at HUMAN_WAIT checkpoints and resolve Approve, Reject, or Signal decisions with durable audit state and resume dispatch.",
  },
  {
    icon: Webhook,
    title: "Inbound Webhooks & Tenant Secrets",
    description:
      "Trigger workflows via HMAC-SHA256 verified webhook endpoints and resolve AES-GCM encrypted {{secret:KEY}} placeholders safely inside HTTP_CALL.",
  },
  {
    icon: Layers,
    title: "Priority-Aware Distributed Execution",
    description:
      "Configure task priority (LOW, NORMAL, HIGH, CRITICAL), retry backoff policies, join semantics, and real-time STOMP/WebSocket status updates.",
  },
  {
    icon: Activity,
    title: "W3C Trace Correlation & Telemetry",
    description:
      "Inspect lifecycle audit timelines by 32-character W3C traceId with OpenTelemetry spans, Prometheus metrics, and Grafana Tempo links.",
  },
];

const ACTIVE_SERVICES = [
  {
    name: "gateway-service",
    role: "Spring Cloud Gateway, RS256 JWT validation, Redis revocation, rate limiting",
  },
  {
    name: "auth-service",
    role: "User registration, credential login, RS256 JWKS, token revocation",
  },
  {
    name: "orchestrator-service",
    role: "DAG scheduling, state machine, HITL waits, webhooks, outbox & telemetry",
  },
  {
    name: "planning-service",
    role: "Goal-to-DAG planning integration and validation support",
  },
  {
    name: "execution-service",
    role: "Isolated task worker execution (HTTP_CALL, TRANSFORM, ECHO, HUMAN_WAIT)",
  },
  {
    name: "memory-service",
    role: "Scoped organizational memory across ORG, WORKFLOW, AGENT, and EXECUTION",
  },
  {
    name: "realtime-service",
    role: "WebSocket / STOMP event fan-out for live workflow and task updates",
  },
];

export default function PublicLandingView() {
  return (
    <div className="min-h-screen bg-[#111418] text-[#E6E8EB]">
      {/* Top Navigation */}
      <header className="sticky top-0 z-30 border-b border-[#30363D] bg-[#111418]/95 backdrop-blur-sm">
        <div className="mx-auto flex h-14 max-w-6xl items-center justify-between px-4 sm:px-6">
          <Link href="/" className="flex items-center gap-2.5">
            <div className="flex h-7 w-7 items-center justify-center rounded-md border border-[#2F8F83]/50 bg-[#2F8F83]/15 font-mono text-xs font-semibold text-[#E6E8EB]">
              OX
            </div>
            <span className="text-sm font-semibold tracking-tight text-[#E6E8EB]">
              OrynX
            </span>
            <span className="hidden rounded border border-[#30363D] bg-[#161A1F] px-1.5 py-0.5 font-mono text-[10px] text-zinc-400 sm:inline">
              Control Plane
            </span>
          </Link>

          <nav
            aria-label="Landing navigation"
            className="hidden items-center gap-6 text-xs font-medium text-zinc-400 md:flex"
          >
            <a href="#capabilities" className="transition-colors hover:text-[#E6E8EB]">
              Capabilities
            </a>
            <a href="#how-it-works" className="transition-colors hover:text-[#E6E8EB]">
              How it works
            </a>
            <a href="#architecture" className="transition-colors hover:text-[#E6E8EB]">
              Architecture
            </a>
          </nav>

          <div className="flex items-center gap-2.5">
            <Link
              href="/login"
              className="rounded-md border border-[#30363D] bg-[#161A1F] px-3 py-1.5 text-xs font-medium text-[#E6E8EB] transition-colors hover:border-[#475569] hover:bg-[#20252B]"
            >
              Log in
            </Link>
            <Link
              href="/register"
              className="rounded-md bg-[#2F8F83] px-3 py-1.5 text-xs font-medium text-white transition-colors hover:bg-[#287B70]"
            >
              Register
            </Link>
          </div>
        </div>
      </header>

      <main>
        {/* Hero Section */}
        <section className="border-b border-[#252A31] bg-[radial-gradient(ellipse_at_top,_rgba(47,143,131,0.12),_transparent_60%)]">
          <div className="mx-auto grid max-w-6xl gap-10 px-4 py-16 sm:px-6 lg:grid-cols-12 lg:items-center lg:py-20">
            <div className="space-y-6 lg:col-span-7">
              <div className="inline-flex items-center gap-2 rounded-full border border-[#2F8F83]/35 bg-[#2F8F83]/10 px-3 py-1 text-[11px] font-medium text-[#79D2C7]">
                <Terminal className="h-3.5 w-3.5" aria-hidden="true" />
                <span>Distributed DAG Orchestration &amp; Execution</span>
              </div>

              <h1 className="text-3xl font-semibold tracking-tight text-[#F8FAFC] sm:text-4xl lg:text-[42px] lg:leading-[1.12]">
                Build, schedule, and govern multi-step workflows with full
                observability.
              </h1>

              <p className="max-w-2xl text-sm leading-6 text-[#9AA3AD] sm:text-base">
                OrynX combines a visual DAG builder, PostgreSQL-backed durable
                cron scheduling, human-in-the-loop approval checkpoints, and
                W3C trace correlation across microservices—without black-box
                state.
              </p>

              <div className="flex flex-wrap items-center gap-3 pt-1">
                <Link
                  href="/register"
                  className="inline-flex items-center gap-2 rounded-md bg-[#2F8F83] px-4 py-2.5 text-sm font-medium text-white transition-colors hover:bg-[#287B70]"
                >
                  Create an account
                  <ArrowRight className="h-4 w-4" aria-hidden="true" />
                </Link>
                <Link
                  href="/login"
                  className="inline-flex items-center gap-2 rounded-md border border-[#30363D] bg-[#161A1F] px-4 py-2.5 text-sm font-medium text-[#E6E8EB] transition-colors hover:border-[#475569] hover:bg-[#20252B]"
                >
                  <KeyRound className="h-4 w-4 text-[#5CC2B6]" aria-hidden="true" />
                  Sign in to workspace
                </Link>
              </div>
            </div>

            {/* Honest Execution Pipeline Preview */}
            <div className="lg:col-span-5">
              <div className="rounded-xl border border-[#30363D] bg-[#161A1F] p-5 shadow-2xl">
                <div className="mb-4 flex items-center justify-between border-b border-[#252A31] pb-3">
                  <span className="font-mono text-[11px] uppercase tracking-wider text-zinc-400">
                    Execution Lifecycle
                  </span>
                  <span className="inline-flex items-center gap-1.5 font-mono text-[11px] text-[#5CC293]">
                    <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
                    Outbox + Kafka
                  </span>
                </div>

                <div className="space-y-2.5 font-mono text-xs">
                  <div className="flex items-center justify-between rounded-md border border-[#30363D] bg-[#111418] px-3 py-2.5">
                    <span className="text-zinc-200">1. Trigger</span>
                    <span className="text-[11px] text-[#5CC2B6]">
                      Manual · Cron · HMAC Webhook
                    </span>
                  </div>
                  <div className="flex items-center justify-between rounded-md border border-[#30363D] bg-[#111418] px-3 py-2.5">
                    <span className="text-zinc-200">2. DAG Dispatch</span>
                    <span className="text-[11px] text-zinc-400">
                      HTTP_CALL · TRANSFORM · Priority
                    </span>
                  </div>
                  <div className="flex items-center justify-between rounded-md border border-amber-500/35 bg-amber-500/5 px-3 py-2.5">
                    <span className="text-amber-200">3. HUMAN_WAIT</span>
                    <span className="text-[11px] text-amber-300">
                      Approve / Reject / Wait
                    </span>
                  </div>
                  <div className="flex items-center justify-between rounded-md border border-[#30363D] bg-[#111418] px-3 py-2.5">
                    <span className="text-zinc-200">4. Trace &amp; Audit</span>
                    <span className="text-[11px] text-emerald-300">
                      W3C traceId · Grafana · Prom
                    </span>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </section>

        {/* Capabilities */}
        <section
          id="capabilities"
          className="mx-auto max-w-6xl px-4 py-14 sm:px-6"
        >
          <div className="mb-8 max-w-2xl">
            <p className="font-mono text-[11px] uppercase tracking-wider text-[#5CC2B6]">
              Implemented Capabilities
            </p>
            <h2 className="mt-1 text-2xl font-semibold text-[#F8FAFC]">
              Built for reliable execution, not opaque demos
            </h2>
          </div>

          <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
            {CAPABILITIES.map((cap) => {
              const Icon = cap.icon;
              return (
                <div
                  key={cap.title}
                  className="rounded-xl border border-[#30363D] bg-[#161A1F] p-5 transition-colors hover:border-[#475569]"
                >
                  <div className="mb-3 flex h-8 w-8 items-center justify-center rounded-md border border-[#30363D] bg-[#111418] text-[#4FB8A9]">
                    <Icon className="h-4 w-4" aria-hidden="true" />
                  </div>
                  <h3 className="text-sm font-semibold text-[#E6E8EB]">
                    {cap.title}
                  </h3>
                  <p className="mt-1.5 text-xs leading-5 text-[#9AA3AD]">
                    {cap.description}
                  </p>
                </div>
              );
            })}
          </div>
        </section>

        {/* How it works */}
        <section
          id="how-it-works"
          className="border-y border-[#252A31] bg-[#161A1F]/40"
        >
          <div className="mx-auto max-w-6xl px-4 py-12 sm:px-6">
            <p className="font-mono text-[11px] uppercase tracking-wider text-[#5CC2B6]">
              Operator Flow
            </p>
            <h2 className="mt-1 text-xl font-semibold text-[#F8FAFC]">
              From definition to audited completion
            </h2>

            <div className="mt-6 grid gap-4 md:grid-cols-3">
              <div className="rounded-lg border border-[#30363D] bg-[#111418] p-4">
                <p className="font-mono text-xs text-[#5CC2B6]">01 · Author</p>
                <p className="mt-1 text-sm font-medium text-[#E6E8EB]">
                  Design or instantiate a DAG
                </p>
                <p className="mt-1 text-xs leading-5 text-[#9AA3AD]">
                  Compose tasks visually in the Designer or start from a
                  curated template with validated dependencies and retry rules.
                </p>
              </div>
              <div className="rounded-lg border border-[#30363D] bg-[#111418] p-4">
                <p className="font-mono text-xs text-[#5CC2B6]">02 · Trigger</p>
                <p className="mt-1 text-sm font-medium text-[#E6E8EB]">
                  Run now, schedule, or ingest webhooks
                </p>
                <p className="mt-1 text-xs leading-5 text-[#9AA3AD]">
                  Launch immediately, attach a timezone-aware cron schedule, or
                  trigger runs via signed inbound HMAC webhooks.
                </p>
              </div>
              <div className="rounded-lg border border-[#30363D] bg-[#111418] p-4">
                <p className="font-mono text-xs text-[#5CC2B6]">03 · Govern</p>
                <p className="mt-1 text-sm font-medium text-[#E6E8EB]">
                  Approve checkpoints &amp; inspect traces
                </p>
                <p className="mt-1 text-xs leading-5 text-[#9AA3AD]">
                  Resolve pending human-in-the-loop waits in-app and trace every
                  transition through OpenTelemetry and Grafana.
                </p>
              </div>
            </div>
          </div>
        </section>

        {/* Active Architecture */}
        <section
          id="architecture"
          className="mx-auto max-w-6xl px-4 py-14 sm:px-6"
        >
          <div className="mb-6 flex flex-wrap items-end justify-between gap-4">
            <div>
              <p className="font-mono text-[11px] uppercase tracking-wider text-[#5CC2B6]">
                Active Service Topology
              </p>
              <h2 className="mt-1 text-xl font-semibold text-[#F8FAFC]">
                Seven focused microservices
              </h2>
            </div>
            <Link
              href="/register"
              className="text-xs font-medium text-[#5CC2B6] hover:underline"
            >
              Sign in or register to inspect live telemetry &rarr;
            </Link>
          </div>

          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
            {ACTIVE_SERVICES.map((svc) => (
              <div
                key={svc.name}
                className="flex items-start gap-3 rounded-lg border border-[#30363D] bg-[#161A1F] p-3.5"
              >
                <Server
                  className="mt-0.5 h-4 w-4 shrink-0 text-[#4FB8A9]"
                  aria-hidden="true"
                />
                <div className="min-w-0">
                  <p className="font-mono text-xs font-medium text-cyan-300">
                    {svc.name}
                  </p>
                  <p className="mt-0.5 text-xs leading-4 text-[#9AA3AD]">
                    {svc.role}
                  </p>
                </div>
              </div>
            ))}
          </div>
        </section>
      </main>

      <footer className="border-t border-[#252A31] bg-[#111418] py-6">
        <div className="mx-auto flex max-w-6xl flex-wrap items-center justify-between gap-4 px-4 text-xs text-zinc-500 sm:px-6">
          <span>OrynX Workflow Control Plane</span>
          <div className="flex items-center gap-4">
            <Link href="/login" className="hover:text-zinc-300">
              Log in
            </Link>
            <Link href="/register" className="hover:text-zinc-300">
              Register
            </Link>
          </div>
        </div>
      </footer>
    </div>
  );
}
