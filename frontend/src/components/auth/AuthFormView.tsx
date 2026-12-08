"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { ShieldCheck, Terminal } from "lucide-react";
import { useState, type FormEvent } from "react";

import {
  sanitizeRedirectPath,
  setStoredAuthToken,
  validateAuthCredentials,
} from "@/lib/auth/session";
import { loginUser, registerUser } from "@/services/api";

export interface AuthFormViewProps {
  mode: "login" | "register";
}

export default function AuthFormView({ mode }: AuthFormViewProps) {
  const router = useRouter();
  const isRegister = mode === "register";

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setError(null);
    setStatusMessage(null);

    const validationError = validateAuthCredentials(email, password, mode);
    if (validationError) {
      setError(validationError);
      return;
    }

    if (isRegister && password !== confirmPassword) {
      setError("Passwords do not match.");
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
      const msg =
        err instanceof Error ? err.message : "Authentication request failed.";
      setError(msg);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="flex min-h-screen items-center justify-center bg-[#070E1B] px-4 py-12 text-[#F1F5FA]">
      <div className="w-full max-w-md rounded-xl border border-[#243656] bg-[#0C1628] p-7 shadow-2xl">
        <div className="mb-6 flex items-center gap-3">
          <div className="flex h-9 w-9 items-center justify-center rounded-md border border-[#F59E3F]/40 bg-[#12203A] text-[#F59E3F]">
            <Terminal className="h-4 w-4" aria-hidden="true" />
          </div>
          <div>
            <p className="font-mono text-[11px] uppercase tracking-wider text-[#7489A8]">
              OrynX Control Plane
            </p>
            <h1 className="text-lg font-semibold text-[#F1F5FA]">
              {isRegister ? "Create an account" : "Sign in to OrynX"}
            </h1>
          </div>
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
              onChange={(e) => setEmail(e.target.value)}
              placeholder="operator@orynx.io"
              className="w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#F59E3F] focus:outline-none"
            />
          </div>

          <div>
            <label
              htmlFor="auth-password"
              className="mb-1.5 block text-xs font-medium text-[#9FB1CA]"
            >
              Password
            </label>
            <input
              id="auth-password"
              type="password"
              autoComplete={isRegister ? "new-password" : "current-password"}
              required
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder={
                isRegister ? "Minimum 8 characters" : "Enter your password"
              }
              className="w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#F59E3F] focus:outline-none"
            />
          </div>

          {isRegister && (
            <div>
              <label
                htmlFor="auth-confirm-password"
                className="mb-1.5 block text-xs font-medium text-[#9FB1CA]"
              >
                Confirm password
              </label>
              <input
                id="auth-confirm-password"
                type="password"
                autoComplete="new-password"
                required
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                placeholder="Re-enter your password"
                className="w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-[#F1F5FA] placeholder-[#506382] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
          )}

          {error && (
            <div
              role="alert"
              className="rounded-md border border-[#E06C75]/40 bg-[#E06C75]/10 px-3 py-2 text-xs text-[#F28F97]"
            >
              {error}
            </div>
          )}

          {statusMessage && (
            <div className="flex items-center gap-2 rounded-md border border-[#2FA376]/40 bg-[#2FA376]/10 px-3 py-2 text-xs text-[#56CFA0]">
              <ShieldCheck className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
              <span>{statusMessage}</span>
            </div>
          )}

          <button
            type="submit"
            disabled={submitting}
            className="w-full cursor-pointer rounded-md bg-[#F59E3F] px-4 py-2 text-sm font-semibold text-[#070E1B] transition-colors hover:bg-[#FFA94D] disabled:cursor-not-allowed disabled:opacity-60"
          >
            {submitting
              ? isRegister
                ? "Creating account..."
                : "Signing in..."
              : isRegister
                ? "Create account"
                : "Sign in"}
          </button>
        </form>

        <div className="mt-6 flex items-center justify-between border-t border-[#243656] pt-4 text-xs text-[#9FB1CA]">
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
              className="font-medium text-[#F7B267] hover:underline"
            >
              {isRegister ? "Sign in" : "Register"}
            </Link>
          </div>
        </div>
      </div>
    </div>
  );
}
