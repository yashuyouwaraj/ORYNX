"use client";

/* eslint-disable @next/next/no-img-element */

import Link from "next/link";
import { useRouter } from "next/navigation";
import {
  AlertCircle,
  ArrowRight,
  Check,
  ChevronDown,
  Copy,
  Eye,
  EyeOff,
  GitBranch,
  Lock,
  ShieldCheck,
  Webhook,
} from "lucide-react";
import { useEffect, useState, type FormEvent } from "react";

import Aurora from "@/components/Aurora";
import AuthParticlesBackground from "@/components/auth/AuthParticlesBackground";
import {
  AnimatedContent,
  BlurText,
  SpotlightCard,
  StarBorder,
} from "@/components/reactbits";
import {
  classifyAuthError,
  formatDiagnosticsForCopy,
  type AuthErrorDisplay,
} from "@/lib/auth/authErrors";
import {
  sanitizeRedirectPath,
  setStoredAuthToken,
  validateAuthCredentials,
} from "@/lib/auth/session";
import { loginUser, registerUser } from "@/services/api";

export interface AuthFormViewProps {
  mode: "login" | "register";
}

const CAPABILITY_PILLS = [
  { label: "Durable DAGs", icon: <GitBranch className="h-3.5 w-3.5 text-[#D9B36C]" aria-hidden="true" /> },
  { label: "Signed Webhooks", icon: <Webhook className="h-3.5 w-3.5 text-[#D9B36C]" aria-hidden="true" /> },
  { label: "Server RBAC", icon: <Lock className="h-3.5 w-3.5 text-[#D9B36C]" aria-hidden="true" /> },
];

export default function AuthFormView({ mode }: AuthFormViewProps) {
  const router = useRouter();
  const isRegister = mode === "register";

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [showConfirmPassword, setShowConfirmPassword] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<AuthErrorDisplay | null>(null);
  const [detailsOpen, setDetailsOpen] = useState(false);
  const [copiedDetails, setCopiedDetails] = useState(false);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [reducedMotion, setReducedMotion] = useState(false);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const mq = window.matchMedia("(prefers-reduced-motion: reduce)");
    const sync = () => setReducedMotion(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);

  const clearErrors = () => {
    if (error) {
      setError(null);
      setDetailsOpen(false);
      setCopiedDetails(false);
    }
  };

  const handleCopyDiagnostics = async () => {
    if (!error?.diagnostics) return;
    try {
      await navigator.clipboard.writeText(formatDiagnosticsForCopy(error.diagnostics));
      setCopiedDetails(true);
      window.setTimeout(() => setCopiedDetails(false), 2000);
    } catch {
      // Ignore clipboard failures
    }
  };

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (submitting) return;
    setError(null);
    setDetailsOpen(false);
    setCopiedDetails(false);
    setStatusMessage(null);

    const validationError = validateAuthCredentials(email, password, mode);
    if (validationError) {
      setError({
        category: "validation",
        heading: isRegister ? "Check your registration details" : "Check your sign-in details",
        message: validationError,
      });
      return;
    }

    if (isRegister && password !== confirmPassword) {
      setError({
        category: "validation",
        heading: "Passwords don't match",
        message: "Please make sure both password fields match before continuing.",
      });
      return;
    }

    setSubmitting(true);
    try {
      const normalizedEmail = email.trim();
      if (isRegister) {
        await registerUser({ email: normalizedEmail, password });
        setStatusMessage("Account created. Signing you in...");
      }
      const token = await loginUser({ email: normalizedEmail, password });
      setStoredAuthToken(token);
      const rawNext =
        typeof window !== "undefined"
          ? new URLSearchParams(window.location.search).get("next")
          : null;
      router.push(sanitizeRedirectPath(rawNext, "/workspace"));
    } catch (err) {
      setError(classifyAuthError(err, mode));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="flex min-h-screen w-full overflow-x-hidden bg-[#080F1D] text-[#F1F5FA]">
      {/* Left Identity Panel (Desktop) */}
      <aside className="relative hidden w-1/2 flex-col justify-between overflow-hidden border-r border-[#1B2B48] bg-[#080F1D] p-10 xl:p-14 lg:flex">
        {/* Ambient Aurora Layer */}
        <div aria-hidden="true" className="pointer-events-none absolute inset-0 z-0">
          {reducedMotion ? (
            <div
              className="h-full w-full"
              style={{
                background:
                  "radial-gradient(65% 50% at 30% 25%, rgba(39, 71, 114, 0.35) 0%, transparent 72%), radial-gradient(50% 45% at 75% 75%, rgba(217, 179, 108, 0.14) 0%, transparent 72%), #080F1D",
              }}
            />
          ) : (
            <Aurora
              colorStops={["#0E203D", "#274772", "#D9B36C"]}
              amplitude={0.82}
              blend={0.55}
              speed={0.32}
              opacity={0.62}
              mouseInteraction={false}
              className="h-full w-full"
            />
          )}
          <div
            className="absolute inset-0"
            style={{
              background:
                "linear-gradient(180deg, rgba(8,15,29,0.55) 0%, rgba(8,15,29,0.28) 50%, rgba(8,15,29,0.85) 100%)",
            }}
          />
        </div>

        {/* Official Brand Logo */}
        <div className="relative z-10">
          <Link href="/" className="inline-flex items-center">
            <img
              src="/assets/Orynx%20Automation%20Platform%20Logo.png"
              alt="ORYNX Automation Platform"
              className="h-10 w-auto object-contain"
            />
          </Link>
        </div>

        {/* Product Introduction & Connected Workflow Preview */}
        <div className="relative z-10 max-w-lg space-y-6">
          <AnimatedContent delayMs={40}>
            <div className="space-y-3">
              <p className="font-mono text-[11px] uppercase tracking-[0.14em] text-[#D9B36C]">
                Distributed Automation Control Plane
              </p>
              <h2 className="text-3xl font-bold leading-tight tracking-tight text-[#F1F5FA] xl:text-4xl">
                Your workflows. Orchestrated.
              </h2>
              <p className="text-sm leading-relaxed text-[#9FB1CA]">
                Build deterministic automations, verify signed webhooks, and govern every execution from a single control plane.
              </p>
            </div>
          </AnimatedContent>

          {/* Compact Connected Workflow Visual */}
          <AnimatedContent delayMs={110}>
            <div className="rounded-xl border border-[#243656]/90 bg-[#0C1628]/85 p-4 shadow-xl backdrop-blur-sm">
              <div className="flex items-center justify-between border-b border-[#1B2B48] pb-2.5">
                <span className="font-mono text-[11px] text-[#9FB1CA]">
                  execution-pipeline.dag
                </span>
                <span className="rounded border border-emerald-500/35 bg-emerald-500/10 px-2 py-0.5 font-mono text-[10px] text-emerald-300">
                  LEASE FENCED
                </span>
              </div>
              <div className="mt-3 grid grid-cols-3 gap-2.5 text-[11px]">
                <div className="rounded-lg border border-[#D9B36C]/35 bg-[#080F1D]/90 p-2.5">
                  <span className="font-mono text-[9px] uppercase text-[#D9B36C]">
                    01 · Trigger
                  </span>
                  <p className="mt-1 font-medium text-[#F1F5FA]">Webhook Ingest</p>
                </div>
                <div className="rounded-lg border border-cyan-500/30 bg-[#080F1D]/90 p-2.5">
                  <span className="font-mono text-[9px] uppercase text-cyan-300">
                    02 · Branch
                  </span>
                  <p className="mt-1 font-medium text-[#F1F5FA]">IF / ELSE Guard</p>
                </div>
                <div className="rounded-lg border border-emerald-500/30 bg-[#080F1D]/90 p-2.5">
                  <span className="font-mono text-[9px] uppercase text-emerald-300">
                    03 · Outbox
                  </span>
                  <p className="mt-1 font-medium text-[#F1F5FA]">Durable Dispatch</p>
                </div>
              </div>
            </div>
          </AnimatedContent>

          <div className="flex flex-wrap gap-2">
            {CAPABILITY_PILLS.map((pill) => (
              <span
                key={pill.label}
                className="inline-flex items-center gap-1.5 rounded-full border border-[#243656] bg-[#0C1628]/80 px-3 py-1 text-xs text-[#9FB1CA]"
              >
                {pill.icon}
                <span>{pill.label}</span>
              </span>
            ))}
          </div>
        </div>

        <div className="relative z-10 flex items-center justify-between text-xs text-[#7489A8]">
          <span>OrynX Control Plane</span>
          <Link href="/" className="hover:text-[#F1F5FA] hover:underline">
            Return to overview
          </Link>
        </div>
      </aside>

      {/* Right Authentication Panel */}
      <main className="relative flex w-full flex-col items-center justify-center overflow-hidden bg-[#080F1D] px-4 py-10 sm:px-6 lg:w-1/2">
        <AuthParticlesBackground />

        {/* Compact Mobile Brand Header */}
        <div className="relative z-10 mb-6 flex w-full max-w-md items-center justify-between lg:hidden">
          <Link href="/" className="inline-flex items-center gap-2.5">
            <img
              src="/assets/Neon%20Oryx%20Orbital%20App%20Icon.png"
              alt="ORYNX"
              className="h-8 w-8 rounded-lg object-contain"
            />
            <span className="text-sm font-semibold tracking-tight text-[#F1F5FA]">
              OrynX Control Plane
            </span>
          </Link>
          <Link
            href="/"
            className="text-xs text-[#7489A8] hover:text-[#F1F5FA]"
          >
            Home
          </Link>
        </div>

        <AnimatedContent delayMs={40} className="relative z-10 w-full max-w-md">
          <SpotlightCard
            spotlightColor="rgba(217, 179, 108, 0.14)"
            className="w-full min-w-0 border-[#D9B36C]/25 bg-[#0C1628]/72 p-6 shadow-[inset_0_1px_0_rgba(241,245,250,0.08),0_24px_60px_rgba(4,9,20,0.68)] backdrop-blur-xl sm:p-8"
          >
            <div className="mb-6 space-y-1.5">
              <div className="flex items-center gap-2.5">
                <img
                  src="/assets/Neon%20Oryx%20Orbital%20App%20Icon.png"
                  alt=""
                  aria-hidden="true"
                  className="hidden h-7 w-7 rounded-md object-contain lg:block"
                />
                <span className="font-mono text-[11px] uppercase tracking-wider text-[#D9B36C]">
                  {isRegister ? "New Workspace Operator" : "Operator Sign In"}
                </span>
              </div>
              <h1 className="text-2xl font-bold tracking-tight text-[#F1F5FA]">
                <BlurText
                  text={isRegister ? "Build something powerful" : "Welcome back"}
                  delayMs={35}
                />
              </h1>
              <p className="text-xs leading-relaxed text-[#9FB1CA]">
                {isRegister
                  ? "Create your ORYNX account and start building automated workflows."
                  : "Sign in to continue orchestrating your workflows."}
              </p>
            </div>

            <form onSubmit={handleSubmit} className="space-y-4" noValidate>
              <div>
                <label
                  htmlFor="auth-email"
                  className="mb-1.5 block text-xs font-medium text-[#9FB1CA]"
                >
                  Email
                </label>
                <input
                  id="auth-email"
                  type="email"
                  autoComplete="email"
                  required
                  value={email}
                  onChange={(e) => {
                    setEmail(e.target.value);
                    clearErrors();
                  }}
                  placeholder="operator@orynx.io"
                  className="w-full rounded-md border border-[#243656]/90 bg-[#080F1D]/85 px-3 py-2.5 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#D9B36C] focus:outline-none"
                />
              </div>

              <div>
                <label
                  htmlFor="auth-password"
                  className="mb-1.5 block text-xs font-medium text-[#9FB1CA]"
                >
                  Password
                </label>
                <div className="relative">
                  <input
                    id="auth-password"
                    type={showPassword ? "text" : "password"}
                    autoComplete={isRegister ? "new-password" : "current-password"}
                    required
                    value={password}
                    onChange={(e) => {
                      setPassword(e.target.value);
                      clearErrors();
                    }}
                    placeholder={
                      isRegister ? "Minimum 8 characters" : "Enter your password"
                    }
                    className="w-full rounded-md border border-[#243656]/90 bg-[#080F1D]/85 py-2.5 pl-3 pr-10 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#D9B36C] focus:outline-none"
                  />
                  <button
                    type="button"
                    onClick={() => setShowPassword((prev) => !prev)}
                    aria-label={showPassword ? "Hide password" : "Show password"}
                    aria-pressed={showPassword}
                    className="absolute inset-y-0 right-0 flex cursor-pointer items-center px-3 text-[#7489A8] transition-colors hover:text-[#F1F5FA]"
                  >
                    {showPassword ? (
                      <EyeOff className="h-4 w-4" aria-hidden="true" />
                    ) : (
                      <Eye className="h-4 w-4" aria-hidden="true" />
                    )}
                  </button>
                </div>
              </div>

              {isRegister && (
                <div>
                  <label
                    htmlFor="auth-confirm-password"
                    className="mb-1.5 block text-xs font-medium text-[#9FB1CA]"
                  >
                    Confirm password
                  </label>
                  <div className="relative">
                    <input
                      id="auth-confirm-password"
                      type={showConfirmPassword ? "text" : "password"}
                      autoComplete="new-password"
                      required
                      value={confirmPassword}
                      onChange={(e) => {
                        setConfirmPassword(e.target.value);
                        clearErrors();
                      }}
                      placeholder="Re-enter your password"
                      className="w-full rounded-md border border-[#243656]/90 bg-[#080F1D]/85 py-2.5 pl-3 pr-10 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#D9B36C] focus:outline-none"
                    />
                    <button
                      type="button"
                      onClick={() => setShowConfirmPassword((prev) => !prev)}
                      aria-label={showConfirmPassword ? "Hide confirm password" : "Show confirm password"}
                      aria-pressed={showConfirmPassword}
                      className="absolute inset-y-0 right-0 flex cursor-pointer items-center px-3 text-[#7489A8] transition-colors hover:text-[#F1F5FA]"
                    >
                      {showConfirmPassword ? (
                        <EyeOff className="h-4 w-4" aria-hidden="true" />
                      ) : (
                        <Eye className="h-4 w-4" aria-hidden="true" />
                      )}
                    </button>
                  </div>
                </div>
              )}

              {error && (
                <div
                  role="alert"
                  aria-live="assertive"
                  className="animate-[orynx-fade-up_220ms_ease-out] rounded-lg border border-[#E06C75]/30 bg-[#111B2E] p-3.5 shadow-sm"
                >
                  <div className="flex items-start gap-2.5">
                    <AlertCircle
                      className="mt-0.5 h-4 w-4 shrink-0 text-[#E06C75]"
                      aria-hidden="true"
                    />
                    <div className="min-w-0 flex-1 space-y-1">
                      <p className="text-[13px] font-semibold leading-snug text-[#F1F5FA]">
                        {error.heading}
                      </p>
                      <p className="text-xs leading-relaxed text-[#9FB1CA]">
                        {error.message}
                      </p>
                      {error.secondary && (
                        <p className="text-[11px] leading-relaxed text-[#7489A8]">
                          {error.secondary}
                        </p>
                      )}

                      {error.diagnostics && (
                        <div className="pt-1.5">
                          <button
                            type="button"
                            onClick={() => setDetailsOpen((prev) => !prev)}
                            aria-expanded={detailsOpen}
                            className="inline-flex cursor-pointer items-center gap-1 text-[11px] font-medium text-[#7489A8] transition-colors hover:text-[#9FB1CA]"
                          >
                            <ChevronDown
                              className={`h-3 w-3 transition-transform duration-150 ${
                                detailsOpen ? "rotate-180" : ""
                              }`}
                              aria-hidden="true"
                            />
                            <span>Technical details</span>
                          </button>

                          {detailsOpen && (
                            <div className="mt-2 rounded-md border border-[#1B2B48] bg-[#080F1D] p-2.5 font-mono text-[10px] text-[#9FB1CA]">
                              <div className="flex items-center justify-between gap-2 border-b border-[#1B2B48] pb-1.5">
                                <span className="uppercase tracking-wider text-[#7489A8]">
                                  Support Diagnostics
                                </span>
                                <button
                                  type="button"
                                  onClick={handleCopyDiagnostics}
                                  className="inline-flex cursor-pointer items-center gap-1 rounded border border-[#243656] bg-[#0C1628] px-1.5 py-0.5 text-[10px] text-[#9FB1CA] transition-colors hover:border-[#344D78] hover:text-[#F1F5FA]"
                                >
                                  {copiedDetails ? (
                                    <>
                                      <Check className="h-2.5 w-2.5 text-emerald-400" aria-hidden="true" />
                                      <span>Copied</span>
                                    </>
                                  ) : (
                                    <>
                                      <Copy className="h-2.5 w-2.5" aria-hidden="true" />
                                      <span>Copy</span>
                                    </>
                                  )}
                                </button>
                              </div>
                              <dl className="mt-1.5 space-y-1">
                                {error.diagnostics.status !== undefined && (
                                  <div className="flex justify-between gap-2">
                                    <dt className="text-[#7489A8]">HTTP Status</dt>
                                    <dd className="text-[#F1F5FA]">{error.diagnostics.status}</dd>
                                  </div>
                                )}
                                {error.diagnostics.correlationId && (
                                  <div className="flex justify-between gap-2">
                                    <dt className="text-[#7489A8]">Correlation ID</dt>
                                    <dd className="truncate text-[#F1F5FA]">
                                      {error.diagnostics.correlationId}
                                    </dd>
                                  </div>
                                )}
                                {error.diagnostics.traceId && (
                                  <div className="flex justify-between gap-2">
                                    <dt className="text-[#7489A8]">Trace ID</dt>
                                    <dd className="truncate text-[#F1F5FA]">
                                      {error.diagnostics.traceId}
                                    </dd>
                                  </div>
                                )}
                              </dl>
                            </div>
                          )}
                        </div>
                      )}
                    </div>
                  </div>
                </div>
              )}

              {statusMessage && (
                <div className="flex items-center gap-2 rounded-md border border-[#2FA376]/40 bg-[#2FA376]/10 px-3 py-2 text-xs text-[#56CFA0]">
                  <ShieldCheck className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                  <span>{statusMessage}</span>
                </div>
              )}

              <StarBorder>
                <button
                  type="submit"
                  disabled={submitting}
                  className="inline-flex w-full cursor-pointer items-center justify-center gap-2 rounded-[10px] bg-[#D9B36C] px-4 py-2.5 text-sm font-semibold text-[#080F1D] transition-colors hover:bg-[#E4C282] disabled:cursor-not-allowed disabled:opacity-60"
                >
                  <span>
                    {submitting
                      ? isRegister
                        ? "Creating account..."
                        : "Signing in..."
                      : isRegister
                        ? "Create account"
                        : "Sign in to ORYNX"}
                  </span>
                  {!submitting && <ArrowRight className="h-4 w-4" aria-hidden="true" />}
                </button>
              </StarBorder>
            </form>

            <p className="mt-4 text-[11px] leading-relaxed text-[#7489A8]">
              Access roles (<span className="font-mono text-[#9FB1CA]">USER</span> /{" "}
              <span className="font-mono text-[#9FB1CA]">ADMIN</span>) are resolved exclusively by the backend from your account record.
            </p>

            <div className="mt-4 flex items-center justify-between border-t border-[#243656] pt-4 text-xs text-[#9FB1CA]">
              <Link href="/" className="text-[#7489A8] hover:text-[#F1F5FA] hover:underline">
                &larr; Back to home
              </Link>
              <div className="flex items-center gap-2">
                <span>
                  {isRegister ? "Already have an account?" : "Need an account?"}
                </span>
                <Link
                  href={(() => {
                    const rawNext =
                      typeof window !== "undefined"
                        ? new URLSearchParams(window.location.search).get("next")
                        : null;
                    const safeNext = rawNext ? sanitizeRedirectPath(rawNext, "") : "";
                    const base = isRegister ? "/login" : "/register";
                    return safeNext
                      ? `${base}?next=${encodeURIComponent(safeNext)}`
                      : base;
                  })()}
                  className="font-medium text-[#D9B36C] hover:underline"
                >
                  {isRegister ? "Sign in" : "Register"}
                </Link>
              </div>
            </div>
          </SpotlightCard>
        </AnimatedContent>
      </main>
    </div>
  );
}
