"use client";

import {
  AlertCircle,
  CheckCircle2,
  Clock,
  Info,
  RotateCcw,
  Send,
} from "lucide-react";
import Link from "next/link";
import { useEffect, useState } from "react";

import {
  generateFormIdempotencyKey,
  validatePublicFormSubmission,
} from "@/lib/forms/helpers";
import {
  getPublicFormMetadata,
  PublicFormApiError,
  submitPublicForm,
} from "@/services/api";
import type {
  FormFieldDefinition,
  FormSubmitResponse,
  PublicFormMetadata,
} from "@/types/form";

interface PublicFormViewProps {
  formKey: string;
}

function buildInitialValues(
  fields: FormFieldDefinition[],
): Record<string, unknown> {
  const initial: Record<string, unknown> = {};
  for (const f of fields) {
    if (f.type === "boolean") {
      initial[f.name] = false;
    } else if (f.type === "select") {
      initial[f.name] = f.options?.[0] ?? "";
    } else {
      initial[f.name] = "";
    }
  }
  return initial;
}

export default function PublicFormView({ formKey }: PublicFormViewProps) {
  const [metadata, setMetadata] = useState<PublicFormMetadata | null>(null);
  const [loadedKey, setLoadedKey] = useState<string | null>(null);
  const [loadError, setLoadError] = useState<{
    message: string;
    status?: number;
  } | null>(null);
  const loading = loadedKey !== formKey;

  const [values, setValues] = useState<Record<string, unknown>>({});
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submissionKey, setSubmissionKey] = useState<string>(() =>
    generateFormIdempotencyKey(),
  );
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<{
    message: string;
    status?: number;
    retryAfterSeconds?: number;
  } | null>(null);
  const [submitResult, setSubmitResult] = useState<FormSubmitResponse | null>(
    null,
  );

  useEffect(() => {
    let cancelled = false;
    getPublicFormMetadata(formKey)
      .then((meta) => {
        if (cancelled) return;
        setMetadata(meta);
        setLoadError(null);
        setValues(buildInitialValues(meta.fields));
      })
      .catch((err) => {
        if (cancelled) return;
        setMetadata(null);
        if (err instanceof PublicFormApiError) {
          if (err.status === 404) {
            setLoadError({
              status: 404,
              message: "This form does not exist or is no longer available.",
            });
          } else if (err.status === 409) {
            setLoadError({
              status: 409,
              message: "This form is currently disabled and not accepting responses.",
            });
          } else {
            setLoadError({ status: err.status, message: err.message });
          }
        } else {
          setLoadError({
            message:
              err instanceof Error ? err.message : "Unable to load form",
          });
        }
      })
      .finally(() => {
        if (!cancelled) setLoadedKey(formKey);
      });
    return () => {
      cancelled = true;
    };
  }, [formKey]);

  const handleFieldChange = (name: string, nextValue: unknown) => {
    setValues((prev) => ({ ...prev, [name]: nextValue }));
    setFieldErrors((prev) => {
      if (!prev[name]) return prev;
      const copy = { ...prev };
      delete copy[name];
      return copy;
    });
  };

  const handleReset = () => {
    if (metadata) {
      setValues(buildInitialValues(metadata.fields));
    }
    setFieldErrors({});
    setSubmitError(null);
    setSubmitResult(null);
    setSubmissionKey(generateFormIdempotencyKey());
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!metadata || submitting) return;

    setSubmitError(null);
    const validation = validatePublicFormSubmission(metadata.fields, values);
    if (!validation.ok) {
      setFieldErrors(validation.fieldErrors);
      setSubmitError({ message: validation.summary, status: 400 });
      return;
    }

    setFieldErrors({});
    setSubmitting(true);
    try {
      const response = await submitPublicForm(
        metadata.formKey,
        validation.payload,
        submissionKey,
      );
      setSubmitResult(response);
    } catch (err) {
      if (err instanceof PublicFormApiError) {
        setSubmitError({
          message: err.message,
          status: err.status,
          retryAfterSeconds: err.retryAfterSeconds,
        });
      } else {
        setSubmitError({
          message:
            err instanceof Error
              ? err.message
              : "Network error submitting form. You can retry safely.",
        });
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <main className="min-h-screen bg-[#070E1B] px-4 py-10 text-zinc-100">
      <div className="mx-auto max-w-xl space-y-6">
        <div className="flex items-center justify-between">
          <Link
            href="/"
            className="inline-flex items-center gap-2 text-xs font-semibold tracking-wider text-zinc-300 hover:text-white"
          >
            <span className="inline-flex h-6 w-6 items-center justify-center rounded border border-[#F59E3F]/50 bg-[#F59E3F]/15 font-mono text-[11px] text-[#F7B267]">
              OX
            </span>
            <span>ORYNX FORMS</span>
          </Link>
          <span className="font-mono text-[11px] text-zinc-500">
            /{formKey}
          </span>
        </div>

        <section className="rounded-2xl border border-[#243656] bg-[#0C1628] p-6 shadow-xl">
          {loading ? (
            <p className="py-12 text-center text-sm text-zinc-400">
              Loading form...
            </p>
          ) : loadError ? (
            <div className="space-y-3 py-6 text-center" role="alert">
              <AlertCircle className="mx-auto h-8 w-8 text-rose-400" />
              <h1 className="text-lg font-semibold text-zinc-100">
                {loadError.status === 409
                  ? "Form Disabled"
                  : loadError.status === 404
                    ? "Form Not Found"
                    : "Unable to Load Form"}
              </h1>
              <p className="text-sm text-zinc-400">{loadError.message}</p>
            </div>
          ) : metadata ? (
            <div className="space-y-5">
              <header className="space-y-1 border-b border-[#1E2F4D] pb-4">
                <h1 className="text-xl font-semibold text-zinc-100">
                  {metadata.name}
                </h1>
                {metadata.description && (
                  <p className="text-sm text-zinc-400">
                    {metadata.description}
                  </p>
                )}
              </header>

              {submitResult ? (
                <div className="space-y-4">
                  {submitResult.status === "DISPATCHED" && (
                    <div
                      role="status"
                      className="rounded-xl border border-emerald-500/40 bg-emerald-500/10 p-4 text-sm text-emerald-200"
                    >
                      <div className="flex items-start gap-3">
                        <CheckCircle2 className="mt-0.5 h-5 w-5 shrink-0 text-emerald-400" />
                        <div className="space-y-1">
                          <p className="font-semibold">Submission received</p>
                          <p className="text-xs text-emerald-200/90">
                            Workflow execution{" "}
                            <span className="font-mono font-semibold">
                              #{submitResult.executionId}
                            </span>{" "}
                            was started.
                          </p>
                          <p className="font-mono text-[11px] text-emerald-300/80">
                            Key: {submitResult.submissionKey}
                          </p>
                        </div>
                      </div>
                    </div>
                  )}

                  {submitResult.status === "RETRY_WAIT" && (
                    <div
                      role="status"
                      className="rounded-xl border border-amber-500/40 bg-amber-500/10 p-4 text-sm text-amber-200"
                    >
                      <div className="flex items-start gap-3">
                        <Clock className="mt-0.5 h-5 w-5 shrink-0 text-amber-400" />
                        <div className="space-y-1">
                          <p className="font-semibold">
                            Submission queued for dispatch
                          </p>
                          <p className="text-xs text-amber-200/90">
                            Your response was durably saved and scheduled for
                            automatic background retry.
                          </p>
                          <p className="font-mono text-[11px] text-amber-300/80">
                            Key: {submitResult.submissionKey}
                          </p>
                        </div>
                      </div>
                    </div>
                  )}

                  {submitResult.status === "DUPLICATE" && (
                    <div
                      role="status"
                      className="rounded-xl border border-sky-500/40 bg-sky-500/10 p-4 text-sm text-sky-200"
                    >
                      <div className="flex items-start gap-3">
                        <Info className="mt-0.5 h-5 w-5 shrink-0 text-sky-400" />
                        <div className="space-y-1">
                          <p className="font-semibold">
                            Already submitted (duplicate request)
                          </p>
                          <p className="text-xs text-sky-200/90">
                            {submitResult.executionId
                              ? `Original execution #${submitResult.executionId} is already recorded.`
                              : "This submission key was already accepted."}
                          </p>
                          <p className="font-mono text-[11px] text-sky-300/80">
                            Key: {submitResult.submissionKey}
                          </p>
                        </div>
                      </div>
                    </div>
                  )}

                  <button
                    type="button"
                    onClick={handleReset}
                    className="inline-flex items-center gap-2 rounded-lg border border-[#243656] bg-[#131E33] px-4 py-2 text-xs font-medium text-zinc-200 hover:border-[#F59E3F]/50"
                  >
                    <RotateCcw className="h-3.5 w-3.5" />
                    Submit another response
                  </button>
                </div>
              ) : (
                <form onSubmit={handleSubmit} className="space-y-4" noValidate>
                  {submitError && (
                    <div
                      role="alert"
                      className="space-y-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-4 py-3 text-xs text-rose-200"
                    >
                      <div className="flex items-start gap-2">
                        <AlertCircle className="mt-0.5 h-4 w-4 shrink-0 text-rose-400" />
                        <div>
                          <p className="font-medium">{submitError.message}</p>
                          {submitError.status === 429 && (
                            <p className="mt-1 text-rose-300">
                              Rate limit exceeded.
                              {submitError.retryAfterSeconds
                                ? ` Retry after ${submitError.retryAfterSeconds}s.`
                                : " Please wait before retrying."}
                            </p>
                          )}
                        </div>
                      </div>
                      {submitError.status === 409 && (
                        <button
                          type="button"
                          onClick={handleReset}
                          className="inline-flex items-center gap-1 rounded border border-rose-400/40 px-2.5 py-1 text-[11px] text-rose-100 hover:bg-rose-500/20"
                        >
                          <RotateCcw className="h-3 w-3" />
                          Start fresh attempt
                        </button>
                      )}
                    </div>
                  )}

                  {metadata.fields.map((field) => {
                    const err = fieldErrors[field.name];
                    const inputId = `form-field-${field.name}`;
                    return (
                      <div key={field.name} className="space-y-1.5">
                        {field.type !== "boolean" && (
                          <label
                            htmlFor={inputId}
                            className="block text-xs font-medium text-zinc-200"
                          >
                            {field.label}
                            {field.required && (
                              <span className="ml-1 text-[#F59E3F]">*</span>
                            )}
                          </label>
                        )}

                        {field.type === "text" && (
                          <input
                            id={inputId}
                            type="text"
                            value={String(values[field.name] ?? "")}
                            onChange={(e) =>
                              handleFieldChange(field.name, e.target.value)
                            }
                            aria-invalid={Boolean(err)}
                            className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                          />
                        )}

                        {field.type === "email" && (
                          <input
                            id={inputId}
                            type="email"
                            value={String(values[field.name] ?? "")}
                            onChange={(e) =>
                              handleFieldChange(field.name, e.target.value)
                            }
                            aria-invalid={Boolean(err)}
                            className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                          />
                        )}

                        {field.type === "number" && (
                          <input
                            id={inputId}
                            type="number"
                            step="any"
                            value={String(values[field.name] ?? "")}
                            onChange={(e) =>
                              handleFieldChange(field.name, e.target.value)
                            }
                            aria-invalid={Boolean(err)}
                            className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                          />
                        )}

                        {field.type === "select" && (
                          <select
                            id={inputId}
                            value={String(values[field.name] ?? "")}
                            onChange={(e) =>
                              handleFieldChange(field.name, e.target.value)
                            }
                            aria-invalid={Boolean(err)}
                            className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                          >
                            {(field.options ?? []).map((opt) => (
                              <option key={opt} value={opt}>
                                {opt}
                              </option>
                            ))}
                          </select>
                        )}

                        {field.type === "boolean" && (
                          <label
                            htmlFor={inputId}
                            className="flex cursor-pointer items-center gap-2.5 rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2.5 text-sm text-zinc-200"
                          >
                            <input
                              id={inputId}
                              type="checkbox"
                              checked={Boolean(values[field.name])}
                              onChange={(e) =>
                                handleFieldChange(field.name, e.target.checked)
                              }
                              className="h-4 w-4 accent-[#F59E3F]"
                            />
                            <span>
                              {field.label}
                              {field.required && (
                                <span className="ml-1 text-[#F59E3F]">*</span>
                              )}
                            </span>
                          </label>
                        )}

                        {err && (
                          <p className="text-xs text-rose-300" role="alert">
                            {err}
                          </p>
                        )}
                      </div>
                    );
                  })}

                  <div className="flex items-center justify-between gap-3 border-t border-[#1E2F4D] pt-4">
                    <span className="truncate font-mono text-[11px] text-zinc-500">
                      Key: {submissionKey}
                    </span>
                    <button
                      type="submit"
                      disabled={submitting}
                      className="inline-flex shrink-0 items-center gap-2 rounded-lg bg-[#F59E3F] px-4 py-2 text-sm font-semibold text-[#070E1B] transition-colors hover:bg-[#F7B267] disabled:cursor-not-allowed disabled:opacity-60"
                    >
                      <Send className="h-4 w-4" />
                      {submitting ? "Submitting..." : "Submit"}
                    </button>
                  </div>
                </form>
              )}
            </div>
          ) : null}
        </section>
      </div>
    </main>
  );
}
