"use client";

/* eslint-disable @next/next/no-img-element */

import Link from "next/link";
import {
  Activity,
  ArrowRight,
  CalendarClock,
  CheckCircle2,
  ClipboardList,
  FileSpreadsheet,
  FolderOpen,
  GitBranch,
  Lock,
  Mail,
  MessageSquare,
  Play,
  Server,
  ShieldCheck,
  Terminal,
  UserCheck,
  Webhook,
  Workflow,
} from "lucide-react";
import { useState } from "react";

import {
  AnimatedContent,
  AnimatedList,
  BlurText,
  BorderGlow,
  CardSwap,
  ChromaGrid,
  CountUp,
  DecryptedText,
  FlowingMenu,
  GlareHover,
  GlassIcons,
  GradientText,
  LogoLoop,
  MagicBento,
  Magnet,
  ReflectiveCard,
  RotatingText,
  SpotlightCard,
  StarBorder,
  Stepper,
} from "@/components/reactbits";
import { LandingGlassHeader } from "@/components/landing/LandingGlassHeader";
import { LandingHoloMosaicBackground } from "@/components/landing/LandingHoloMosaicBackground";

const SUPPORTED_LOGOS = [
  { id: "github", label: "GitHub", badge: "HMAC", icon: <GitBranch className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "gmail", label: "Gmail", badge: "OAuth", icon: <Mail className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "sheets", label: "Google Sheets", badge: "OAuth", icon: <FileSpreadsheet className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "drive", label: "Google Drive", badge: "OAuth", icon: <FolderOpen className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "slack", label: "Slack", badge: "Signed", icon: <MessageSquare className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "webhooks", label: "Webhooks", badge: "Core", icon: <Webhook className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "cron", label: "Cron Schedules", badge: "Core", icon: <CalendarClock className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
  { id: "forms", label: "Hosted Forms", badge: "Core", icon: <ClipboardList className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" /> },
];

const CHROMA_INTEGRATIONS = [
  {
    id: "github",
    title: "GitHub Webhooks",
    subtitle: "Raw-body HMAC SHA-256 verification and X-GitHub-Delivery deduplication for issues, PRs, pushes, and workflow runs.",
    badge: "HMAC-SHA256",
    accent: "rgba(245, 158, 63, 0.2)",
    icon: <GitBranch className="h-5 w-5" aria-hidden="true" />,
  },
  {
    id: "gmail",
    title: "Gmail OAuth 2.0",
    subtitle: "Least-privilege gmail.readonly polling with sender, subject, label, and query filters plus encrypted token refresh.",
    badge: "OAuth 2.0",
    accent: "rgba(56, 189, 248, 0.18)",
    icon: <Mail className="h-5 w-5" aria-hidden="true" />,
  },
  {
    id: "sheets",
    title: "Google Sheets",
    subtitle: "Spreadsheet row-change detection with key-column tracking and deterministic cursor checkpoints.",
    badge: "OAuth 2.0",
    accent: "rgba(16, 185, 129, 0.18)",
    icon: <FileSpreadsheet className="h-5 w-5" aria-hidden="true" />,
  },
  {
    id: "drive",
    title: "Google Drive",
    subtitle: "Folder and MIME-type scoped file ingestion with normalized metadata and automatic token renewal.",
    badge: "OAuth 2.0",
    accent: "rgba(245, 158, 63, 0.16)",
    icon: <FolderOpen className="h-5 w-5" aria-hidden="true" />,
  },
  {
    id: "slack",
    title: "Slack Events & Slash",
    subtitle: "Signing-secret timestamp replay protection, URL verification, and workspace-isolated event dispatch.",
    badge: "Signed v0",
    accent: "rgba(56, 189, 248, 0.16)",
    icon: <MessageSquare className="h-5 w-5" aria-hidden="true" />,
  },
  {
    id: "triggers",
    title: "Webhooks, Cron & Forms",
    subtitle: "Timezone-aware cron slots, public hosted forms, manual idempotency keys, and workflow-to-workflow chaining.",
    badge: "Phase 1 Core",
    accent: "rgba(16, 185, 129, 0.16)",
    icon: <Webhook className="h-5 w-5" aria-hidden="true" />,
  },
];

const HERO_DAG_STAGES = [
  {
    id: "trigger",
    kind: "TRIGGER",
    name: "github.pull_request.opened",
    detail: "X-Hub-Signature-256 verified · delivery deduplicated",
    tone: "border-[#F59E3F]/60 bg-[#F59E3F]/10 text-[#F7B267]",
  },
  {
    id: "condition",
    kind: "IF_ELSE",
    name: "Branch & Label Guard",
    detail: "Evaluate base_ref == main && risk_tier != low",
    tone: "border-cyan-500/50 bg-cyan-500/10 text-cyan-300",
  },
  {
    id: "approval",
    kind: "HUMAN_WAIT",
    name: "Security Lead Sign-off",
    detail: "Durable checkpoint · resumes via signed signal",
    tone: "border-amber-400/50 bg-amber-400/10 text-amber-300",
  },
  {
    id: "outbox",
    kind: "OUTBOX",
    name: "Slack Alert + Child Chain",
    detail: "Transactional outbox · lease-fenced execution",
    tone: "border-emerald-500/50 bg-emerald-500/10 text-emerald-300",
  },
];

const WALKTHROUGH_CARDS = [
  {
    id: "author",
    label: "Step 01 · Authoring",
    title: "Visual DAG Designer with Cycle & Depth Guards",
    description: "Compose triggers, HTTP calls, IF/ELSE branches, loops, data maps, and sub-workflows with instant structural validation.",
    content: (
      <div className="space-y-4">
        <div className="flex items-center justify-between border-b border-[#1B2B48] pb-3">
          <span className="font-mono text-xs text-[#F7B267]">orchestrator-service / DagValidator</span>
          <span className="rounded bg-emerald-500/15 px-2 py-0.5 font-mono text-[10px] text-emerald-300">ACYCLIC · VALID</span>
        </div>
        <div className="grid gap-3 sm:grid-cols-3">
          {["IF_ELSE", "DATA_MAP", "CALL_WORKFLOW"].map((node) => (
            <div key={node} className="rounded-lg border border-[#243656] bg-[#070E1B] p-3">
              <p className="font-mono text-[10px] text-[#7489A8]">TASK NODE</p>
              <p className="mt-1 text-xs font-semibold text-[#F1F5FA]">{node}</p>
            </div>
          ))}
        </div>
        <p className="text-xs text-[#9FB1CA]">
          Immutable workflow snapshots ensure in-flight executions finish on the exact version that started them.
        </p>
      </div>
    ),
  },
  {
    id: "ingest",
    label: "Step 02 · Ingestion",
    title: "Durable Trigger & Connector Acceptance",
    description: "Every webhook, cron slot, form submission, and OAuth poll is persisted before dispatch—no accepted event is silently dropped.",
    content: (
      <div className="space-y-4">
        <div className="flex items-center justify-between border-b border-[#1B2B48] pb-3">
          <span className="font-mono text-xs text-[#F7B267]">trigger_deliveries / idempotency_key</span>
          <span className="rounded bg-[#F59E3F]/15 px-2 py-0.5 font-mono text-[10px] text-[#F7B267]">DEDUPLICATED</span>
        </div>
        <div className="space-y-2 font-mono text-xs">
          <div className="flex justify-between rounded bg-[#070E1B] px-3 py-2 text-[#9FB1CA]">
            <span>X-GitHub-Delivery</span>
            <span className="text-emerald-300">UNIQUE INDEX ENFORCED</span>
          </div>
          <div className="flex justify-between rounded bg-[#070E1B] px-3 py-2 text-[#9FB1CA]">
            <span>Schedule Slot Claim</span>
            <span className="text-emerald-300">LEASE + FENCING TOKEN</span>
          </div>
        </div>
      </div>
    ),
  },
  {
    id: "execute",
    label: "Step 03 · Execution",
    title: "Lease-Fenced Workers & Checkpointed Recovery",
    description: "Workers claim tasks with bounded leases, checkpoint intermediate state, and recover cleanly after restarts.",
    content: (
      <div className="space-y-4">
        <div className="flex items-center justify-between border-b border-[#1B2B48] pb-3">
          <span className="font-mono text-xs text-[#F7B267]">execution-service / OutboxDispatcher</span>
          <span className="rounded bg-cyan-500/15 px-2 py-0.5 font-mono text-[10px] text-cyan-300">KAFKA + POSTGRES</span>
        </div>
        <div className="grid grid-cols-2 gap-3 text-xs">
          <div className="rounded-lg border border-[#243656] bg-[#070E1B] p-3">
            <p className="text-[#7489A8]">Retry Policy</p>
            <p className="mt-1 font-semibold text-[#F1F5FA]">Exponential Backoff</p>
          </div>
          <div className="rounded-lg border border-[#243656] bg-[#070E1B] p-3">
            <p className="text-[#7489A8]">Orphan Recovery</p>
            <p className="mt-1 font-semibold text-[#F1F5FA]">Automatic Lease Reclaim</p>
          </div>
        </div>
      </div>
    ),
  },
];

const RELIABILITY_EVENTS = [
  {
    id: "ev-1",
    title: "HMAC Signature & Replay Guard",
    meta: "WEBHOOK · VERIFIED",
    detail: "Constant-time signature verification and timestamp window enforcement.",
  },
  {
    id: "ev-2",
    title: "Transactional Outbox Dispatch",
    meta: "OUTBOX · DURABLE",
    detail: "PostgreSQL state commit and Kafka event publication stay atomic.",
  },
  {
    id: "ev-3",
    title: "Lease Expiration Reclaim",
    meta: "WORKER · FENCED",
    detail: "Stale worker leases are reclaimed without duplicate side effects.",
  },
  {
    id: "ev-4",
    title: "Encrypted Credential Vault",
    meta: "AES-GCM · ISOLATED",
    detail: "OAuth refresh tokens and tenant secrets never appear in logs or JSON.",
  },
];

export default function PublicLandingView() {
  const [selectedStage, setSelectedStage] = useState(0);
  const activeStage = HERO_DAG_STAGES[selectedStage] ?? HERO_DAG_STAGES[0];

  return (
    <div className="relative min-h-screen overflow-x-clip bg-[#070E1B] text-[#F1F5FA] selection:bg-[#F59E3F]/30 selection:text-[#F1F5FA]">
      {/* Single continuous interactive WebGL Holo Mosaic background across the entire landing page */}
      <LandingHoloMosaicBackground />

      {/* Floating Glass Surface Top Navigation */}
      <LandingGlassHeader />

      {/* Hero Section */}
      <section className="relative z-10 overflow-hidden border-b border-[#1B2B48]/80">
        {/* Subtle readability scrim & warm amber workflow-preview accent */}
        <div
          aria-hidden="true"
          className="pointer-events-none absolute inset-0"
          style={{
            background:
              "linear-gradient(90deg, rgba(7,14,27,0.72) 0%, rgba(7,14,27,0.36) 54%, rgba(7,14,27,0.18) 100%)",
          }}
        />
        <div
          aria-hidden="true"
          className="pointer-events-none absolute right-0 top-12 h-[420px] w-[520px] rounded-full opacity-35 blur-3xl"
          style={{
            background:
              "radial-gradient(circle, rgba(245,158,63,0.20) 0%, rgba(12,22,40,0) 72%)",
          }}
        />

        <div className="relative z-10 mx-auto grid max-w-7xl gap-10 px-4 py-14 sm:px-6 lg:grid-cols-12 lg:items-center lg:py-20">
          <div className="min-w-0 space-y-6 lg:col-span-6">
              <h1 className="text-[clamp(1.5rem,5.2vw,2.15rem)] font-bold leading-[1.15] tracking-tight text-[#F1F5FA] sm:text-[clamp(2.15rem,3.4vw,2.95rem)]">
                <span className="block">
                  <BlurText text="Automate critical" />
                </span>
                <span className="block">
                  <BlurText text="workflows with" delayMs={55} />
                </span>
                <span className="block h-[1.22em] overflow-hidden">
                  <GradientText className="inline-block whitespace-nowrap">
                    <RotatingText
                      words={[
                        "signed webhooks.",
                        "deterministic recovery.",
                        "human-in-the-loop gates.",
                        "native integrations.",
                      ]}
                    />
                  </GradientText>
                </span>
              </h1>

              <p className="max-w-xl text-sm leading-relaxed text-[#9FB1CA] sm:text-base">
                OrynX unites visual DAG authoring, durable trigger ingestion, and encrypted app integrations
                inside a lease-fenced distributed execution engine.
              </p>

              <div className="flex flex-wrap items-center gap-3 pt-1">
                <Magnet>
                  <StarBorder>
                    <Link
                      href="/workspace"
                      className="inline-flex items-center gap-2 rounded-lg bg-[#F59E3F] px-5 py-2.5 text-sm font-semibold text-[#070E1B] transition-colors hover:bg-[#FFA94D]"
                    >
                      <Play className="h-4 w-4" aria-hidden="true" />
                      Launch Workspace
                    </Link>
                  </StarBorder>
                </Magnet>
                <Link
                  href="/designer"
                  className="inline-flex items-center gap-2 rounded-lg border border-[#243656] bg-[#0C1628] px-5 py-2.5 text-sm font-medium text-[#F1F5FA] transition-colors hover:border-[#344D78] hover:bg-[#12203A]"
                >
                  <GitBranch className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />
                  Explore Designer
                </Link>
              </div>

              <div className="grid grid-cols-3 gap-4 border-t border-[#1B2B48] pt-6">
                <div>
                  <p className="font-mono text-xl font-bold text-[#F1F5FA]">
                    <CountUp to={5} />
                  </p>
                  <p className="text-xs text-[#7489A8]">Trigger Frameworks</p>
                </div>
                <div>
                  <p className="font-mono text-xl font-bold text-[#F1F5FA]">
                    <CountUp to={9} />
                  </p>
                  <p className="text-xs text-[#7489A8]">Flow &amp; Data Nodes</p>
                </div>
                <div>
                  <p className="font-mono text-xl font-bold text-[#F1F5FA]">
                    <CountUp to={32} />
                  </p>
                  <p className="text-xs text-[#7489A8]">Max Chain Depth</p>
                </div>
              </div>
            </div>

            {/* Interactive Real Product DAG Showcase */}
            <div className="min-w-0 lg:col-span-6">
              <BorderGlow active className="bg-[#0C1628]/95 p-5 shadow-2xl">
                <div className="flex items-center justify-between border-b border-[#1B2B48] pb-3">
                  <div className="flex items-center gap-2">
                    <Terminal className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />
                    <span className="font-mono text-xs font-semibold text-[#F1F5FA]">
                      prod-security-triage.dag
                    </span>
                  </div>
                  <span className="rounded border border-emerald-500/40 bg-emerald-500/10 px-2 py-0.5 font-mono text-[10px] text-emerald-300">
                    ACTIVE · v4
                  </span>
                </div>

                <div className="mt-4 space-y-2.5">
                  {HERO_DAG_STAGES.map((stage, idx) => {
                    const isSelected = idx === selectedStage;
                    return (
                      <button
                        key={stage.id}
                        type="button"
                        onClick={() => setSelectedStage(idx)}
                        className={`flex w-full cursor-pointer items-center justify-between rounded-lg border px-3.5 py-2.5 text-left transition-all ${
                          isSelected
                            ? "border-[#F59E3F]/65 bg-[#12203A]"
                            : "border-[#1B2B48] bg-[#070E1B]/80 hover:border-[#243656]"
                        }`}
                      >
                        <div className="min-w-0">
                          <div className="flex items-center gap-2">
                            <span className={`rounded border px-1.5 py-0.5 font-mono text-[10px] ${stage.tone}`}>
                              {stage.kind}
                            </span>
                            <span className="truncate text-xs font-semibold text-[#F1F5FA]">
                              {stage.name}
                            </span>
                          </div>
                          <p className="mt-1 truncate font-mono text-[11px] text-[#7489A8]">
                            {stage.detail}
                          </p>
                        </div>
                        <CheckCircle2
                          className={`h-4 w-4 shrink-0 ${isSelected ? "text-[#F59E3F]" : "text-[#344D78]"}`}
                          aria-hidden="true"
                        />
                      </button>
                    );
                  })}
                </div>

                <div className="mt-4 flex items-center justify-between rounded-lg border border-[#1B2B48] bg-[#070E1B] px-3.5 py-2.5 text-xs">
                  <span className="text-[#9FB1CA]">
                    Selected stage: <strong className="text-[#F1F5FA]">{activeStage.kind}</strong>
                  </span>
                  <span className="font-mono text-[11px] text-[#F7B267]">
                    <DecryptedText text="LEASE_FENCED · IDEMPOTENT" />
                  </span>
                </div>
              </BorderGlow>
            </div>
          </div>
      </section>

      {/* Integrations Marquee + ChromaGrid */}
      <section id="integrations" className="relative z-10 border-b border-[#1B2B48]/80 bg-[#070E1B]/72 py-14 backdrop-blur-[1px]">
        <div className="mx-auto max-w-7xl space-y-10 px-4 sm:px-6">
          <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
            <div>
              <p className="font-mono text-[11px] uppercase tracking-widest text-[#F7B267]">
                Native Connectors &amp; Triggers
              </p>
              <h2 className="mt-1 text-2xl font-bold tracking-tight text-[#F1F5FA]">
                Built for real event ingestion
              </h2>
            </div>
            <Link
              href="/integrations"
              className="inline-flex items-center gap-1.5 text-xs font-medium text-[#F7B267] hover:underline"
            >
              View connector registry
              <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
            </Link>
          </div>

          <LogoLoop items={SUPPORTED_LOGOS} />

          <AnimatedContent>
            <ChromaGrid items={CHROMA_INTEGRATIONS} />
          </AnimatedContent>
        </div>
      </section>

      {/* Product Walkthrough: CardSwap + Stepper */}
      <section id="product" className="relative z-10 border-b border-[#1B2B48]/80 bg-[#070E1B]/45 py-16">
        <div className="mx-auto max-w-7xl space-y-10 px-4 sm:px-6">
          <div className="max-w-2xl">
            <p className="font-mono text-[11px] uppercase tracking-widest text-[#F7B267]">
              Architecture Walkthrough
            </p>
            <h2 className="mt-1 text-2xl font-bold tracking-tight text-[#F1F5FA] sm:text-3xl">
              From authoring to durable execution
            </h2>
          </div>

          <CardSwap items={WALKTHROUGH_CARDS} />

          <div className="pt-2">
            <Stepper
              steps={[
                { id: "s1", title: "Configure Trigger", subtitle: "Phase 1 & 2 Ingress", detail: "Manual, Cron, Webhook, Form, or Connector event" },
                { id: "s2", title: "Validate DAG", subtitle: "Orchestrator Guard", detail: "Cycle detection, depth bounds & version snapshot" },
                { id: "s3", title: "Claim & Execute", subtitle: "Distributed Runtime", detail: "Lease-fenced workers with retry & checkpoints" },
                { id: "s4", title: "Observe & Audit", subtitle: "Telemetry & RBAC", detail: "Trace correlation, delivery history & RBAC audit" },
              ]}
            />
          </div>
        </div>
      </section>

      {/* Feature Bento & Reflective Highlights */}
      <section className="relative z-10 border-b border-[#1B2B48]/80 bg-[#070E1B]/68 py-16">
        <div className="mx-auto max-w-7xl space-y-8 px-4 sm:px-6">
          <div className="max-w-2xl">
            <p className="font-mono text-[11px] uppercase tracking-widest text-[#F7B267]">
              Platform Capabilities
            </p>
            <h2 className="mt-1 text-2xl font-bold tracking-tight text-[#F1F5FA]">
              Engineered for control, not guesswork
            </h2>
          </div>

          <MagicBento>
            <SpotlightCard className="p-6 md:col-span-4">
              <div className="flex items-start gap-4">
                <GlassIcons icon={<Workflow className="h-5 w-5" aria-hidden="true" />} tone="amber" />
                <div>
                  <h3 className="text-base font-semibold text-[#F1F5FA]">
                    Phase 3 Workflow Control-Flow &amp; Data Nodes
                  </h3>
                  <p className="mt-1.5 text-sm text-[#9FB1CA]">
                    Branch with IF/ELSE and Switch, fan-in with Merge, iterate with Loop, pause with Wait,
                    chain with Call Workflow, and shape payloads via Data Map, CSV Parse, and HTML Extract.
                  </p>
                </div>
              </div>
            </SpotlightCard>

            <ReflectiveCard className="md:col-span-2">
              <GlassIcons icon={<Lock className="h-5 w-5" aria-hidden="true" />} tone="cyan" />
              <h3 className="mt-4 text-base font-semibold text-[#F1F5FA]">
                AES-GCM Credential Vault
              </h3>
              <p className="mt-1.5 text-sm text-[#9FB1CA]">
                OAuth tokens and tenant secrets are encrypted at rest with versioned keys and redacted from API responses.
              </p>
            </ReflectiveCard>

            <ReflectiveCard className="md:col-span-2">
              <GlassIcons icon={<UserCheck className="h-5 w-5" aria-hidden="true" />} tone="emerald" />
              <h3 className="mt-4 text-base font-semibold text-[#F1F5FA]">
                Human-in-the-Loop Approvals
              </h3>
              <p className="mt-1.5 text-sm text-[#9FB1CA]">
                Pause sensitive pipelines for explicit operator approval or external signal dispatch before resuming.
              </p>
            </ReflectiveCard>

            <SpotlightCard className="p-6 md:col-span-4">
              <div className="flex items-start gap-4">
                <GlassIcons icon={<ShieldCheck className="h-5 w-5" aria-hidden="true" />} tone="navy" />
                <div>
                  <h3 className="text-base font-semibold text-[#F1F5FA]">
                    Server-Enforced RBAC &amp; Audit Trails
                  </h3>
                  <p className="mt-1.5 text-sm text-[#9FB1CA]">
                    Tenant isolation for every user, plus role-gated Administration, Organization, and Permissions governance backed by JWT claims and Spring Security.
                  </p>
                </div>
              </div>
            </SpotlightCard>
          </MagicBento>
        </div>
      </section>

      {/* Reliability & Telemetry */}
      <section id="reliability" className="relative z-10 border-b border-[#1B2B48]/80 bg-[#070E1B]/80 py-16">
        <div className="mx-auto grid max-w-7xl gap-8 px-4 sm:px-6 lg:grid-cols-12 lg:items-start">
          <div className="space-y-4 lg:col-span-5">
            <p className="font-mono text-[11px] uppercase tracking-widest text-[#F7B267]">
              Runtime Guarantees
            </p>
            <h2 className="text-2xl font-bold tracking-tight text-[#F1F5FA]">
              Observable outcomes for every accepted event
            </h2>
            <p className="text-sm leading-relaxed text-[#9FB1CA]">
              Every execution carries trigger provenance, correlation IDs, lease history, and delivery audit logs across orchestrator and execution services.
            </p>
            <FlowingMenu
              items={[
                { label: "Open Execution Workspace", meta: "/workspace", href: "/workspace" },
                { label: "Author DAG in Designer", meta: "/designer", href: "/designer" },
                { label: "Manage App Integrations", meta: "/integrations", href: "/integrations" },
              ]}
            />
          </div>

          <div className="lg:col-span-7">
            <AnimatedList>
              {RELIABILITY_EVENTS.map((ev) => (
                <GlareHover key={ev.id} className="rounded-xl border border-[#243656] bg-[#0C1628] p-4">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5">
                      <Activity className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />
                      <span className="text-sm font-semibold text-[#F1F5FA]">{ev.title}</span>
                    </div>
                    <span className="rounded border border-[#243656] bg-[#070E1B] px-2 py-0.5 font-mono text-[10px] text-[#F7B267]">
                      {ev.meta}
                    </span>
                  </div>
                  <p className="mt-1.5 text-xs text-[#9FB1CA]">{ev.detail}</p>
                </GlareHover>
              ))}
            </AnimatedList>
          </div>
        </div>
      </section>

      {/* Final CTA & Footer */}
      <footer className="relative z-10 bg-gradient-to-b from-[#070E1B]/45 via-[#070E1B]/78 to-[#070E1B]/95 py-14">
        <div className="mx-auto max-w-7xl px-4 sm:px-6">
          <div className="flex flex-col items-start justify-between gap-6 rounded-2xl border border-[#243656] bg-[#0C1628] p-8 sm:flex-row sm:items-center">
            <div>
              <h2 className="text-xl font-bold text-[#F1F5FA]">
                Ready to orchestrate your next workflow?
              </h2>
              <p className="mt-1 text-sm text-[#9FB1CA]">
                Sign in with your OrynX account or register to start building in the visual designer.
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-3">
              <StarBorder>
                <Link
                  href="/register"
                  className="inline-flex items-center gap-2 rounded-lg bg-[#F59E3F] px-5 py-2.5 text-sm font-semibold text-[#070E1B] hover:bg-[#FFA94D]"
                >
                  Create Account
                  <ArrowRight className="h-4 w-4" aria-hidden="true" />
                </Link>
              </StarBorder>
              <Link
                href="/login"
                className="rounded-lg border border-[#243656] bg-[#070E1B] px-5 py-2.5 text-sm font-medium text-[#F1F5FA] hover:border-[#344D78]"
              >
                Sign In
              </Link>
            </div>
          </div>

          <div className="mt-10 flex flex-col items-center justify-between gap-4 border-t border-[#1B2B48] pt-6 text-xs text-[#7489A8] sm:flex-row">
            <div className="flex items-center gap-2">
              <Server className="h-3.5 w-3.5 text-[#F59E3F]" aria-hidden="true" />
              <span>OrynX Distributed Workflow Control Plane</span>
            </div>
            <div className="flex items-center gap-5">
              <Link href="/workspace" className="hover:text-[#F1F5FA]">Workspace</Link>
              <Link href="/designer" className="hover:text-[#F1F5FA]">Designer</Link>
              <Link href="/integrations" className="hover:text-[#F1F5FA]">Integrations</Link>
              <Link href="/login" className="hover:text-[#F1F5FA]">Sign In</Link>
            </div>
          </div>
        </div>
      </footer>
    </div>
  );
}
