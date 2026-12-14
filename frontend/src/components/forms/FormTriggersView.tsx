"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  Check,
  CheckCircle2,
  ClipboardList,
  Copy,
  ExternalLink,
  Plus,
  Power,
  RefreshCw,
  Trash2,
  X,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { EmptyState } from "@/components/ui/StateViews";
import { AUTH_CHANGED_EVENT, getStoredAuthToken } from "@/lib/auth/session";
import {
  buildPublicFormPath,
  buildPublicFormUrl,
  validateCreateFormTriggerForm,
  type CreateFormTriggerFieldDraft,
} from "@/lib/forms/helpers";
import {
  createFormTrigger,
  deleteFormTrigger,
  disableFormTrigger,
  enableFormTrigger,
  getFormSubmissionsPage,
  getFormTriggersPage,
  getWorkflowsPage,
  testFormTrigger,
  updateFormTrigger,
} from "@/services/api";
import type {
  FormSubmission,
  FormSubmissionStatus,
  FormTrigger,
  UpdateFormTriggerPayload,
  FormFieldType,
  FormTriggerTestResponse,
} from "@/types/form";
import type { Workflow } from "@/types/workflow";
import { extractHttpStatus } from "@/utils/organizationHelpers";

function submissionBadgeClass(status: FormSubmissionStatus): string {
  switch (status) {
    case "DISPATCHED":
      return "border-emerald-500/40 bg-emerald-500/12 text-emerald-300";
    case "RETRY_WAIT":
    case "CLAIMED":
    case "PENDING":
    case "DUPLICATE":
      return "border-amber-500/40 bg-amber-500/12 text-amber-300";
    case "FAILED":
      return "border-rose-500/40 bg-rose-500/12 text-rose-300";
  }
}

function formatTs(ts?: number | null): string {
  if (!ts) return "—";
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return String(ts);
  }
}

const DEFAULT_FIELD_DRAFT: CreateFormTriggerFieldDraft = {
  name: "email",
  label: "Work Email",
  type: "email",
  required: true,
  optionsText: "",
};

export default function FormTriggersView() {
  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getStoredAuthToken() ?? "",
    () => "",
  );

  const [triggers, setTriggers] = useState<FormTrigger[]>([]);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [loadedTriggersKey, setLoadedTriggersKey] = useState<string | null>(
    null,
  );
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);

  const [submissions, setSubmissions] = useState<FormSubmission[]>([]);
  const [loadedSubmissionsKey, setLoadedSubmissionsKey] = useState<
    string | null
  >(null);
  const [submissionsError, setSubmissionsError] = useState<string | null>(null);
  const [submissionsPage, setSubmissionsPage] = useState(0);
  const [submissionsTotalPages, setSubmissionsTotalPages] = useState(0);

  const [showCreateForm, setShowCreateForm] = useState(false);
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [workflowIdInput, setWorkflowIdInput] = useState("");
  const [formKey, setFormKey] = useState("");
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [fields, setFields] = useState<CreateFormTriggerFieldDraft[]>([
    { ...DEFAULT_FIELD_DRAFT },
  ]);
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  // Edit form state
  const [editingTriggerId, setEditingTriggerId] = useState<number | null>(null);
  const [editName, setEditName] = useState("");
  const [editDescription, setEditDescription] = useState("");
  const [editFields, setEditFields] = useState<CreateFormTriggerFieldDraft[]>([
    { ...DEFAULT_FIELD_DRAFT },
  ]);
  const [editError, setEditError] = useState<string | null>(null);
  // Form test state
  const [testFormValues, setTestFormValues] = useState<Record<string, unknown>>({});
  const [testFormLoading, setTestFormLoading] = useState(false);
  const [testFormResult, setTestFormResult] = useState<FormTriggerTestResponse | null>(null);
  const [testFormError, setTestFormError] = useState<string | null>(null);

  const [triggersNonce, setTriggersNonce] = useState(0);
  const [submissionsNonce, setSubmissionsNonce] = useState(0);

  const refreshTriggers = useCallback(() => {
    setTriggersNonce((n) => n + 1);
  }, []);

  const refreshSubmissions = useCallback(() => {
    setSubmissionsNonce((n) => n + 1);
  }, []);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setTestFormValues({});
    setTestFormResult(null);
    setTestFormError(null);
  }, [selectedId]);

  const triggersKey = `${authToken}:${page}:${triggersNonce}`;
  const submissionsKey = `${authToken}:${selectedId ?? ""}:${submissionsPage}:${submissionsNonce}`;
  const loading = Boolean(authToken) && loadedTriggersKey !== triggersKey;
  const submissionsLoading =
    Boolean(authToken && selectedId) && loadedSubmissionsKey !== submissionsKey;
  const visibleTriggers = useMemo(() => (authToken ? triggers : []), [authToken, triggers]);
  const visibleSubmissions = useMemo(
    () => (authToken && selectedId ? submissions : []),
    [authToken, selectedId, submissions],
  );

  useEffect(() => {
    if (!authToken) {
      return;
    }
    let cancelled = false;
    getFormTriggersPage(authToken, page, 20)
      .then((res) => {
        if (cancelled) return;
        setTriggers(res.content);
        setTotalPages(res.totalPages ?? 0);
        setLoadError(null);
        setSelectedId((prev) => {
          if (prev && res.content.some((item) => item.id === prev)) {
            return prev;
          }
          return res.content[0]?.id ?? null;
        });
      })
      .catch((err) => {
        if (cancelled) return;
        setLoadError(
          err instanceof Error ? err.message : "Failed to load form triggers",
        );
      })
      .finally(() => {
        if (!cancelled) setLoadedTriggersKey(triggersKey);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, page, triggersKey]);

  useEffect(() => {
    if (!authToken || !showCreateForm) return;
    let cancelled = false;
    getWorkflowsPage(authToken, 0, 50)
      .then((res) => {
        if (cancelled) return;
        setWorkflows(res.content);
        if (!workflowIdInput && res.content.length > 0) {
          setWorkflowIdInput(String(res.content[0].id));
        }
      })
      .catch(() => {
        // User can still enter a workflow ID manually if list fails
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, showCreateForm, workflowIdInput]);

  useEffect(() => {
    if (!authToken || !selectedId) {
      return;
    }
    let cancelled = false;
    getFormSubmissionsPage(selectedId, authToken, submissionsPage, 20)
      .then((res) => {
        if (cancelled) return;
        setSubmissions(res.content);
        setSubmissionsTotalPages(res.totalPages ?? 0);
        setSubmissionsError(null);
      })
      .catch((err) => {
        if (cancelled) return;
        setSubmissionsError(
          err instanceof Error
            ? err.message
            : "Failed to load form submissions",
        );
      })
      .finally(() => {
        if (!cancelled) setLoadedSubmissionsKey(submissionsKey);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, selectedId, submissionsPage, submissionsKey]);

  const selectedTrigger = useMemo(
    () => visibleTriggers.find((t) => t.id === selectedId) ?? null,
    [visibleTriggers, selectedId],
  );

  const handleCopy = async (label: string, text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedKey(label);
      setTimeout(() => setCopiedKey(null), 1800);
    } catch {
      // Clipboard may be unavailable in restricted contexts
    }
  };

  const handleAddField = () => {
    if (fields.length >= 50) return;
    setFields((prev) => [
      ...prev,
      {
        name: `field_${prev.length + 1}`,
        label: `Field ${prev.length + 1}`,
        type: "text",
        required: false,
        optionsText: "",
      },
    ]);
  };

  const handleRemoveField = (index: number) => {
    setFields((prev) => prev.filter((_, idx) => idx !== index));
  };

  const handleFieldChange = (
    index: number,
    patch: Partial<CreateFormTriggerFieldDraft>,
  ) => {
    setFields((prev) =>
      prev.map((item, idx) => (idx === index ? { ...item, ...patch } : item)),
    );
  };

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setFormError(null);
    setActionError(null);
    setActionSuccess(null);

    const validation = validateCreateFormTriggerForm({
      workflowId: workflowIdInput,
      formKey,
      name,
      description,
      fields,
    });
    if (!validation.ok) {
      setFormError(validation.error);
      return;
    }

    setSubmitting(true);
    try {
      const created = await createFormTrigger(validation.payload, authToken);
      setShowCreateForm(false);
      setFormKey("");
      setName("");
      setDescription("");
      setFields([{ ...DEFAULT_FIELD_DRAFT }]);
      setSelectedId(created.id);
      setSubmissionsPage(0);
      setActionSuccess(
        `Form trigger "${created.formKey}" registered. Share its public URL to start accepting submissions.`,
      );
      refreshTriggers();
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 409) {
        setFormError("A form trigger with that formKey already exists.");
      } else if (status === 404) {
        setFormError("Target workflow not found or not owned by your account.");
      } else {
        setFormError(
          err instanceof Error ? err.message : "Failed to create form trigger",
        );
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleToggleEnabled = async (trigger: FormTrigger) => {
    setActionError(null);
    setActionSuccess(null);
    try {
      const updated = trigger.enabled
        ? await disableFormTrigger(trigger.id, authToken)
        : await enableFormTrigger(trigger.id, authToken);
      setTriggers((prev) =>
        prev.map((item) => (item.id === updated.id ? updated : item)),
      );
      setActionSuccess(
        `Form trigger "${updated.formKey}" is now ${updated.enabled ? "enabled" : "disabled"}.`,
      );
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to update form trigger",
      );
    }
  };

  const handleDelete = async (trigger: FormTrigger) => {
    setActionError(null);
    setActionSuccess(null);
    try {
      await deleteFormTrigger(trigger.id, authToken);
      setActionSuccess(`Deleted form trigger "${trigger.formKey}".`);
      if (selectedId === trigger.id) {
        setSelectedId(null);
      }
      refreshTriggers();
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to delete form trigger",
      );
    }
  };

  const handleEditStart = (trigger: FormTrigger) => {
    setEditingTriggerId(trigger.id);
    setEditName(trigger.name);
    setEditDescription(trigger.description ?? "");
    setEditFields(
      trigger.fields.map((f) => ({
        name: f.name,
        label: f.label,
        type: f.type,
        required: f.required,
        optionsText: f.options?.join(", ") ?? "",
      }))
    );
    setEditError(null);
    setActionError(null);
    setActionSuccess(null);
  };

  const handleEditCancel = () => {
    setEditingTriggerId(null);
    setEditName("");
    setEditDescription("");
    setEditFields([{ ...DEFAULT_FIELD_DRAFT }]);
    setEditError(null);
  };

  const handleTestForm = async () => {
    if (!selectedTrigger || !authToken || testFormLoading) return;
    setTestFormLoading(true);
    setTestFormError(null);
    setTestFormResult(null);
    try {
      const res = await testFormTrigger(selectedTrigger.id, testFormValues, authToken);
      setTestFormResult(res);
    } catch (e) {
      setTestFormError(e instanceof Error ? e.message : "Test failed");
    } finally {
      setTestFormLoading(false);
    }
  };

  const handleEditAddField = () => {
    if (editFields.length >= 50) return;
    setEditFields((prev) => [
      ...prev,
      {
        name: `field_${prev.length + 1}`,
        label: `Field ${prev.length + 1}`,
        type: "text",
        required: false,
        optionsText: "",
      },
    ]);
  };

  const handleEditRemoveField = (index: number) => {
    setEditFields((prev) => prev.filter((_, idx) => idx !== index));
  };

  const handleEditFieldChange = (
    index: number,
    patch: Partial<CreateFormTriggerFieldDraft>,
  ) => {
    setEditFields((prev) =>
      prev.map((item, idx) => (idx === index ? { ...item, ...patch } : item)),
    );
  };

  const handleEditSave = async (trigger: FormTrigger) => {
    if (!authToken || submitting) return;
    setEditError(null);
    setActionError(null);
    setActionSuccess(null);
    setSubmitting(true);

    const payload: UpdateFormTriggerPayload = {};
    let hasChanges = false;

    if (editName.trim() !== trigger.name) {
      payload.name = editName.trim();
      hasChanges = true;
    }
    if (editDescription.trim() !== (trigger.description ?? "")) {
      // Send "" explicitly when cleared: backend treats "" as clear, absent as unchanged.
      payload.description = editDescription.trim();
      hasChanges = true;
    }
    // Check if fields changed
    const currentFieldsJson = JSON.stringify(
      trigger.fields.map((f) => ({
        name: f.name,
        label: f.label,
        type: f.type,
        required: f.required,
        options: f.options,
      }))
    );
    const newFieldsJson = JSON.stringify(
      editFields.map((f) => ({
        name: f.name,
        label: f.label,
        type: f.type,
        required: f.required,
        options: f.type === "select" && f.optionsText ? f.optionsText.split(",").map((s) => s.trim()) : undefined,
      }))
    );
    if (currentFieldsJson !== newFieldsJson) {
      payload.fields = editFields.map((f) => ({
        name: f.name,
        label: f.label,
        type: f.type as FormFieldType,
        required: f.required,
        options: f.type === "select" && f.optionsText ? f.optionsText.split(",").map((s) => s.trim()) : undefined,
      }));
      hasChanges = true;
    }

    if (!hasChanges) {
      setEditError("No changes to save");
      setSubmitting(false);
      return;
    }

    try {
      const updated = await updateFormTrigger(trigger.id, payload, authToken);
      setTriggers((prev) => prev.map((t) => (t.id === updated.id ? updated : t)));
      setEditingTriggerId(null);
      setEditName("");
      setEditDescription("");
      setEditFields([{ ...DEFAULT_FIELD_DRAFT }]);
      setActionSuccess(`Form trigger "${updated.formKey}" updated.`);
    } catch (err) {
      setEditError(err instanceof Error ? err.message : "Failed to update form trigger.");
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="space-y-6">
      <PageHeader
        title="Form Triggers"
        subtitle="Publish hosted public forms that validate inputs and dispatch idempotent workflow runs."
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              onClick={refreshTriggers}
              disabled={loading}
              sx={{
                borderColor: "#243656",
                color: "#E2E8F0",
                textTransform: "none",
              }}
            >
              Refresh
            </Button>
            <Button
              variant="contained"
              size="small"
              startIcon={<Plus className="h-3.5 w-3.5" />}
              onClick={() => {
                setShowCreateForm((v) => !v);
                setFormError(null);
              }}
              sx={{
                backgroundColor: "#F59E3F",
                color: "#070E1B",
                fontWeight: 600,
                textTransform: "none",
                "&:hover": { backgroundColor: "#F7B267" },
              }}
            >
              {showCreateForm ? "Close Builder" : "New Form Trigger"}
            </Button>
          </div>
        }
      />

      {actionError && (
        <div
          role="alert"
          className="flex items-center justify-between gap-3 rounded-lg border border-rose-500/40 bg-rose-500/10 px-4 py-3 text-sm text-rose-200"
        >
          <div className="flex items-center gap-2">
            <AlertCircle className="h-4 w-4 shrink-0 text-rose-400" />
            <span>{actionError}</span>
          </div>
          <button
            type="button"
            onClick={() => setActionError(null)}
            aria-label="Dismiss error"
            className="text-rose-300 hover:text-white"
          >
            <X className="h-4 w-4" />
          </button>
        </div>
      )}

      {actionSuccess && (
        <div
          role="status"
          className="flex items-center justify-between gap-3 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-4 py-3 text-sm text-emerald-200"
        >
          <div className="flex items-center gap-2">
            <CheckCircle2 className="h-4 w-4 shrink-0 text-emerald-400" />
            <span>{actionSuccess}</span>
          </div>
          <button
            type="button"
            onClick={() => setActionSuccess(null)}
            aria-label="Dismiss notice"
            className="text-emerald-300 hover:text-white"
          >
            <X className="h-4 w-4" />
          </button>
        </div>
      )}

      {showCreateForm && (
        <form
          onSubmit={handleCreate}
          className="space-y-4 rounded-xl border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold text-zinc-100">
              Create Form Trigger
            </h2>
            <span className="text-xs text-zinc-400">
              Public endpoint requires Idempotency-Key on submission
            </span>
          </div>

          {formError && (
            <div
              role="alert"
              className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
            >
              {formError}
            </div>
          )}

          <div className="grid gap-4 md:grid-cols-2">
            <label className="block space-y-1 text-xs">
              <span className="font-medium text-zinc-300">Target Workflow</span>
              {workflows.length > 0 ? (
                <select
                  value={workflowIdInput}
                  onChange={(e) => setWorkflowIdInput(e.target.value)}
                  className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                >
                  {workflows.map((wf) => (
                    <option key={wf.id} value={String(wf.id)}>
                      #{wf.id} — {wf.name}
                    </option>
                  ))}
                </select>
              ) : (
                <input
                  type="number"
                  min={1}
                  value={workflowIdInput}
                  onChange={(e) => setWorkflowIdInput(e.target.value)}
                  placeholder="Workflow ID"
                  className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                />
              )}
            </label>

            <label className="block space-y-1 text-xs">
              <span className="font-medium text-zinc-300">
                Form Key (URL slug)
              </span>
              <input
                type="text"
                value={formKey}
                onChange={(e) => setFormKey(e.target.value)}
                placeholder="e.g. contact-intake"
                className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
              />
            </label>

            <label className="block space-y-1 text-xs">
              <span className="font-medium text-zinc-300">Display Name</span>
              <input
                type="text"
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="Customer Onboarding Intake"
                className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
              />
            </label>

            <label className="block space-y-1 text-xs">
              <span className="font-medium text-zinc-300">
                Description (optional)
              </span>
              <input
                type="text"
                value={description}
                onChange={(e) => setDescription(e.target.value)}
                placeholder="Shown above the hosted form"
                className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
              />
            </label>
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between">
              <span className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
                Form Fields ({fields.length}/50)
              </span>
              <button
                type="button"
                onClick={handleAddField}
                className="inline-flex items-center gap-1 rounded-md border border-[#243656] bg-[#131E33] px-2.5 py-1 text-xs font-medium text-[#F7B267] hover:border-[#F59E3F]/50"
              >
                <Plus className="h-3.5 w-3.5" />
                Add Field
              </button>
            </div>

            <div className="space-y-2">
              {fields.map((field, idx) => (
                <div
                  key={idx}
                  className="grid gap-2 rounded-lg border border-[#1E2F4D] bg-[#070E1B] p-3 md:grid-cols-12"
                >
                  <input
                    type="text"
                    value={field.name}
                    onChange={(e) =>
                      handleFieldChange(idx, { name: e.target.value })
                    }
                    placeholder="fieldKey"
                    aria-label={`Field ${idx + 1} name`}
                    className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 font-mono text-xs text-zinc-100 md:col-span-3"
                  />
                  <input
                    type="text"
                    value={field.label}
                    onChange={(e) =>
                      handleFieldChange(idx, { label: e.target.value })
                    }
                    placeholder="Display Label"
                    aria-label={`Field ${idx + 1} label`}
                    className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-3"
                  />
                  <select
                    value={field.type}
                    onChange={(e) =>
                      handleFieldChange(idx, { type: e.target.value })
                    }
                    aria-label={`Field ${idx + 1} type`}
                    className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-2"
                  >
                    <option value="text">text</option>
                    <option value="email">email</option>
                    <option value="number">number</option>
                    <option value="boolean">boolean</option>
                    <option value="select">select</option>
                  </select>
                  <label className="flex items-center gap-1.5 text-xs text-zinc-300 md:col-span-2">
                    <input
                      type="checkbox"
                      checked={field.required}
                      onChange={(e) =>
                        handleFieldChange(idx, { required: e.target.checked })
                      }
                      className="accent-[#F59E3F]"
                    />
                    Required
                  </label>
                  <div className="flex items-center justify-end md:col-span-2">
                    <button
                      type="button"
                      onClick={() => handleRemoveField(idx)}
                      disabled={fields.length <= 1}
                      aria-label={`Remove field ${idx + 1}`}
                      className="rounded p-1 text-zinc-400 hover:bg-rose-500/15 hover:text-rose-300 disabled:opacity-40"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </button>
                  </div>
                  {field.type === "select" && (
                    <input
                      type="text"
                      value={field.optionsText ?? ""}
                      onChange={(e) =>
                        handleFieldChange(idx, { optionsText: e.target.value })
                      }
                      placeholder="Comma-separated options: starter, pro, enterprise"
                      aria-label={`Field ${idx + 1} options`}
                      className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-12"
                    />
                  )}
                </div>
              ))}
            </div>
          </div>

          <div className="flex justify-end gap-2 pt-2">
            <Button
              type="button"
              variant="outlined"
              size="small"
              onClick={() => setShowCreateForm(false)}
              sx={{
                borderColor: "#243656",
                color: "#CBD5E1",
                textTransform: "none",
              }}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={submitting}
              sx={{
                backgroundColor: "#F59E3F",
                color: "#070E1B",
                fontWeight: 600,
                textTransform: "none",
                "&:hover": { backgroundColor: "#F7B267" },
              }}
            >
              {submitting ? "Creating..." : "Create Form Trigger"}
            </Button>
          </div>
        </form>
      )}

      {loadError ? (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/40 bg-rose-500/10 p-4 text-sm text-rose-200"
        >
          {loadError}
        </div>
      ) : loading ? (
        <div className="rounded-xl border border-[#243656] bg-[#0C1628] p-8 text-center text-sm text-zinc-400">
          Loading form triggers...
        </div>
      ) : visibleTriggers.length === 0 ? (
        <EmptyState
          title="No form triggers yet"
          description="Create a form trigger to publish a hosted intake page that validates submissions and starts your workflow."
          action={
            <Button
              variant="contained"
              size="small"
              startIcon={<Plus className="h-3.5 w-3.5" />}
              onClick={() => setShowCreateForm(true)}
              sx={{
                backgroundColor: "#F59E3F",
                color: "#070E1B",
                fontWeight: 600,
                textTransform: "none",
              }}
            >
              Create Form Trigger
            </Button>
          }
        />
      ) : (
        <div className="grid gap-6 lg:grid-cols-12">
          {/* Trigger List */}
          <div className="space-y-3 lg:col-span-5">
            {visibleTriggers.map((trigger) => {
              const isSelected = trigger.id === selectedId;
              const publicPath = buildPublicFormPath(trigger.formKey);
              const publicUrl = buildPublicFormUrl(trigger.formKey);
              return (
                <div
                  key={trigger.id}
                  onClick={() => {
                    setSelectedId(trigger.id);
                    setSubmissionsPage(0);
                  }}
                  className={`cursor-pointer rounded-xl border p-4 transition-colors ${
                    isSelected
                      ? "border-[#F59E3F]/60 bg-[#131E33]"
                      : "border-[#243656] bg-[#0C1628] hover:border-[#334B75]"
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <ClipboardList className="h-4 w-4 shrink-0 text-[#F59E3F]" />
                        <span className="truncate font-semibold text-zinc-100">
                          {trigger.name}
                        </span>
                      </div>
                      <p className="mt-0.5 font-mono text-xs text-zinc-400">
                        {trigger.formKey} · {trigger.fields.length} field
                        {trigger.fields.length === 1 ? "" : "s"}
                      </p>
                    </div>
                    <span
                      className={`shrink-0 rounded-full border px-2 py-0.5 text-[11px] font-medium ${
                        trigger.enabled
                          ? "border-emerald-500/40 bg-emerald-500/12 text-emerald-300"
                          : "border-zinc-600 bg-zinc-800/60 text-zinc-400"
                      }`}
                    >
                      {trigger.enabled ? "Enabled" : "Disabled"}
                    </span>
                  </div>

                  <div className="mt-3 flex flex-wrap items-center gap-2 text-xs">
                    <Link
                      href={`/workflows/${trigger.workflowId}`}
                      onClick={(e) => e.stopPropagation()}
                      className="text-zinc-300 hover:text-[#F7B267] hover:underline"
                    >
                      Workflow #{trigger.workflowId}
                    </Link>
                    <span className="text-zinc-600">·</span>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        handleCopy(trigger.formKey, publicUrl);
                      }}
                      className="inline-flex items-center gap-1 text-[#F7B267] hover:underline"
                    >
                      {copiedKey === trigger.formKey ? (
                        <>
                          <Check className="h-3 w-3" />
                          Copied URL
                        </>
                      ) : (
                        <>
                          <Copy className="h-3 w-3" />
                          Copy public URL
                        </>
                      )}
                    </button>
                    <Link
                      href={publicPath}
                      target="_blank"
                      rel="noopener noreferrer"
                      onClick={(e) => e.stopPropagation()}
                      className="inline-flex items-center gap-1 text-zinc-300 hover:text-white hover:underline"
                    >
                      Open form
                      <ExternalLink className="h-3 w-3" />
                    </Link>
                  </div>

                  <div className="mt-3 flex items-center justify-end gap-2 border-t border-[#1E2F4D] pt-2.5">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        handleToggleEnabled(trigger);
                      }}
                      className="inline-flex items-center gap-1 rounded border border-[#243656] px-2.5 py-1 text-xs text-zinc-200 hover:border-[#F59E3F]/50"
                    >
                      <Power className="h-3 w-3" />
                      {trigger.enabled ? "Disable" : "Enable"}
                    </button>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        handleDelete(trigger);
                      }}
                      className="inline-flex items-center gap-1 rounded border border-rose-500/30 px-2.5 py-1 text-xs text-rose-300 hover:bg-rose-500/15"
                    >
                      <Trash2 className="h-3 w-3" />
                      Delete
                    </button>
                  </div>
                </div>
              );
            })}

            {totalPages > 1 && (
              <div className="flex items-center justify-between text-xs text-zinc-400">
                <button
                  type="button"
                  disabled={page === 0}
                  onClick={() => setPage((p) => Math.max(0, p - 1))}
                  className="rounded border border-[#243656] px-2.5 py-1 disabled:opacity-40"
                >
                  Previous
                </button>
                <span>
                  Page {page + 1} of {totalPages}
                </span>
                <button
                  type="button"
                  disabled={page + 1 >= totalPages}
                  onClick={() => setPage((p) => p + 1)}
                  className="rounded border border-[#243656] px-2.5 py-1 disabled:opacity-40"
                >
                  Next
                </button>
              </div>
            )}
          </div>

          {/* Submission Audit History */}
          <div className="rounded-xl border border-[#243656] bg-[#0C1628] p-5 lg:col-span-7">
            {selectedTrigger ? (
              <div className="space-y-4">
                <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[#1E2F4D] pb-3">
                  <div>
                    <h3 className="text-sm font-semibold text-zinc-100">
                      Submissions — {selectedTrigger.name}
                    </h3>
                    <p className="mt-0.5 font-mono text-xs text-zinc-400">
                      Public URL: {buildPublicFormPath(selectedTrigger.formKey)}
                    </p>
                  </div>
                  <div className="flex items-center gap-1.5">
                    {editingTriggerId === selectedTrigger.id ? (
                      <>
                        <button
                          type="button"
                          onClick={() => void handleEditSave(selectedTrigger)}
                          disabled={submitting}
                          className="inline-flex items-center gap-1 rounded border border-[#F59E3F] bg-[#F59E3F]/20 px-2.5 py-1 text-xs text-[#F59E3F] hover:bg-[#F59E3F]/30"
                        >
                          <Check className="h-3 w-3" />
                          Save
                        </button>
                        <button
                          type="button"
                          onClick={handleEditCancel}
                          disabled={submitting}
                          className="inline-flex items-center gap-1 rounded border border-[#243656] px-2.5 py-1 text-xs text-zinc-200 hover:border-[#F59E3F]/50"
                        >
                          <X className="h-3 w-3" />
                          Cancel
                        </button>
                      </>
                    ) : (
                      <button
                        type="button"
                        onClick={() => void handleEditStart(selectedTrigger)}
                        disabled={submitting}
                        className="inline-flex items-center gap-1 rounded border border-[#243656] px-2.5 py-1 text-xs text-zinc-200 hover:border-[#F59E3F]/50"
                      >
                        <RefreshCw className="h-3 w-3" />
                        Edit
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={refreshSubmissions}
                      disabled={submissionsLoading}
                      className="inline-flex items-center gap-1 rounded border border-[#243656] px-2.5 py-1 text-xs text-zinc-300 hover:border-[#F59E3F]/50"
                    >
                      <RefreshCw className="h-3 w-3" />
                      Refresh
                    </button>
                  </div>
                </div>

                {/* Edit Form Trigger Form */}
                {editingTriggerId === selectedTrigger.id && (
                  <form
                    onSubmit={(e) => {
                      e.preventDefault();
                      void handleEditSave(selectedTrigger!);
                    }}
                    className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-4"
                  >
                    {editError && (
                      <div
                        role="alert"
                        className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
                      >
                        {editError}
                      </div>
                    )}

                    <div className="grid gap-4 md:grid-cols-2">
                      <label className="block space-y-1 text-xs">
                        <span className="font-medium text-zinc-300">Display Name</span>
                        <input
                          type="text"
                          value={editName}
                          onChange={(e) => setEditName(e.target.value)}
                          maxLength={120}
                          className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                        />
                      </label>

                      <label className="block space-y-1 text-xs">
                        <span className="font-medium text-zinc-300">
                          Description (optional)
                        </span>
                        <input
                          type="text"
                          value={editDescription}
                          onChange={(e) => setEditDescription(e.target.value)}
                          placeholder="Shown above the hosted form"
                          className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-sm text-zinc-100 focus:border-[#F59E3F] focus:outline-none"
                        />
                      </label>
                    </div>

                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <span className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
                          Form Fields ({editFields.length}/50)
                        </span>
                        <button
                          type="button"
                          onClick={handleEditAddField}
                          className="inline-flex items-center gap-1 rounded-md border border-[#243656] bg-[#131E33] px-2.5 py-1 text-xs font-medium text-[#F7B267] hover:border-[#F59E3F]/50"
                        >
                          <Plus className="h-3.5 w-3.5" />
                          Add Field
                        </button>
                      </div>

                      <div className="space-y-2">
                        {editFields.map((field, idx) => (
                          <div
                            key={idx}
                            className="grid gap-2 rounded-lg border border-[#1E2F4D] bg-[#070E1B] p-3 md:grid-cols-12"
                          >
                            <input
                              type="text"
                              value={field.name}
                              onChange={(e) =>
                                handleEditFieldChange(idx, { name: e.target.value })
                              }
                              placeholder="fieldKey"
                              aria-label={`Field ${idx + 1} name`}
                              className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 font-mono text-xs text-zinc-100 md:col-span-3"
                            />
                            <input
                              type="text"
                              value={field.label}
                              onChange={(e) =>
                                handleEditFieldChange(idx, { label: e.target.value })
                              }
                              placeholder="Display Label"
                              aria-label={`Field ${idx + 1} label`}
                              className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-3"
                            />
                            <select
                              value={field.type}
                              onChange={(e) =>
                                handleEditFieldChange(idx, { type: e.target.value })
                              }
                              aria-label={`Field ${idx + 1} type`}
                              className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-2"
                            >
                              <option value="text">text</option>
                              <option value="email">email</option>
                              <option value="number">number</option>
                              <option value="boolean">boolean</option>
                              <option value="select">select</option>
                            </select>
                            <label className="flex items-center gap-1.5 text-xs text-zinc-300 md:col-span-2">
                              <input
                                type="checkbox"
                                checked={field.required}
                                onChange={(e) =>
                                  handleEditFieldChange(idx, { required: e.target.checked })
                                }
                                className="accent-[#F59E3F]"
                              />
                              Required
                            </label>
                            <div className="flex items-center justify-end md:col-span-2">
                              <button
                                type="button"
                                onClick={() => handleEditRemoveField(idx)}
                                disabled={editFields.length <= 1}
                                aria-label={`Remove field ${idx + 1}`}
                                className="rounded p-1 text-zinc-400 hover:bg-rose-500/15 hover:text-rose-300 disabled:opacity-40"
                              >
                                <Trash2 className="h-3.5 w-3.5" />
                              </button>
                            </div>
                            {field.type === "select" && (
                              <input
                                type="text"
                                value={field.optionsText ?? ""}
                                onChange={(e) =>
                                  handleEditFieldChange(idx, { optionsText: e.target.value })
                                }
                                placeholder="Comma-separated options: starter, pro, enterprise"
                                aria-label={`Field ${idx + 1} options`}
                                className="rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1.5 text-xs text-zinc-100 md:col-span-12"
                              />
                            )}
                          </div>
                        ))}
                      </div>
                    </div>

                    <div className="flex justify-end gap-2 pt-2">
                      <button
                        type="button"
                        onClick={handleEditCancel}
                        disabled={submitting}
                        className="inline-flex items-center gap-1 rounded border border-[#243656] px-3 py-1.5 text-xs text-zinc-200 hover:border-[#F59E3F]/50"
                      >
                        <X className="h-3 w-3" />
                        Cancel
                      </button>
                      <button
                        type="submit"
                        disabled={submitting}
                        className="inline-flex items-center gap-1 rounded bg-[#F59E3F] px-3 py-1.5 text-xs font-medium text-[#070E1B] hover:bg-[#F7B267]"
                      >
                        {submitting ? "Saving..." : "Save Changes"}
                      </button>
                    </div>
                  </form>
                )}

                <div className="space-y-3 rounded-lg border border-[#1B2B48] bg-[#070E1B] p-4 mb-4">
                  <p className="text-xs font-semibold text-[#F1F5FA]">Test Trigger (simulation)</p>
                  <div className="rounded border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">Test only — no workflow execution will be created.</div>
                  {selectedTrigger.fields.map((f) => (
                    <div key={f.name} className="space-y-1">
                      <label className="block text-[11px] text-zinc-400">{f.label}{f.required ? ' *' : ''}</label>
                      {f.type === 'boolean' ? (
                        <input type="checkbox" checked={!!testFormValues[f.name]} onChange={(e) => setTestFormValues(v => ({...v, [f.name]: e.target.checked}))} />
                      ) : f.type === 'select' ? (
                        <select className="w-full rounded border border-[#1B2B48] bg-[#0A1628] px-2 py-1.5 text-xs text-[#F1F5FA]" value={String(testFormValues[f.name] ?? '')} onChange={(e) => setTestFormValues(v => ({...v, [f.name]: e.target.value}))}>
                          <option value="">-- select --</option>
                          {(f.options || []).map(opt => <option key={opt} value={opt}>{opt}</option>)}
                        </select>
                      ) : f.type === 'number' ? (
                        <input type="number" className="w-full rounded border border-[#1B2B48] bg-[#0A1628] px-2 py-1.5 text-xs text-[#F1F5FA]" value={testFormValues[f.name] !== undefined ? String(testFormValues[f.name]) : ''} onChange={(e) => setTestFormValues(v => ({...v, [f.name]: e.target.value === '' ? undefined : Number(e.target.value)}))} />
                      ) : (
                        <input type={f.type === 'email' ? 'email' : 'text'} className="w-full rounded border border-[#1B2B48] bg-[#0A1628] px-2 py-1.5 text-xs text-[#F1F5FA]" value={String(testFormValues[f.name] ?? '')} onChange={(e) => setTestFormValues(v => ({...v, [f.name]: e.target.value}))} />
                      )}
                    </div>
                  ))}
                  <Button variant="contained" size="small" disabled={testFormLoading || !authToken} onClick={() => void handleTestForm()}>{testFormLoading ? 'Testing...' : 'Run Test'}</Button>
                  {testFormError && <div role="alert" className="rounded border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200">{testFormError}</div>}
                  {testFormResult && <div className={`rounded border px-3 py-2 text-xs ${testFormResult.valid ? 'border-emerald-500/40 bg-emerald-500/10 text-emerald-200' : 'border-rose-500/40 bg-rose-500/10 text-rose-200'}`}><p className="font-semibold">{testFormResult.valid ? 'Valid (test passed)' : 'Invalid (test found issues)'}</p>{testFormResult.issues && testFormResult.issues.length > 0 && <ul className="mt-2 list-disc pl-4 space-y-1">{testFormResult.issues.map((issue, idx) => <li key={idx}>{issue.field ? <span className="font-mono">{issue.field}:</span> : ''} {issue.message}</li>)}</ul>}</div>}
                </div>

                {submissionsError ? (
                  <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-200">
                    {submissionsError}
                  </div>
                ) : submissionsLoading ? (
                  <p className="py-8 text-center text-xs text-zinc-400">
                    Loading submission history...
                  </p>
                ) : visibleSubmissions.length === 0 ? (
                  <p className="py-8 text-center text-xs text-zinc-400">
                    No submissions recorded for this form yet.
                  </p>
                ) : (
                  <div className="overflow-x-auto">
                    <table className="w-full text-left text-xs">
                      <thead>
                        <tr className="border-b border-[#1E2F4D] text-zinc-400">
                          <th className="pb-2 pr-3 font-medium">Status</th>
                          <th className="pb-2 pr-3 font-medium">
                            Submission Key
                          </th>
                          <th className="pb-2 pr-3 font-medium">Attempts</th>
                          <th className="pb-2 pr-3 font-medium">Execution</th>
                          <th className="pb-2 font-medium">Submitted</th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-[#17253F]">
                        {visibleSubmissions.map((sub) => (
                          <tr key={sub.id} className="align-top">
                            <td className="py-2.5 pr-3">
                              <span
                                className={`inline-block rounded border px-1.5 py-0.5 text-[10px] font-semibold ${submissionBadgeClass(sub.status)}`}
                              >
                                {sub.status}
                              </span>
                            </td>
                            <td className="py-2.5 pr-3 font-mono text-zinc-200">
                              <div>{sub.submissionKey}</div>
                              {sub.failureReason && (
                                <div className="mt-1 text-[11px] text-rose-300">
                                  {sub.failureReason}
                                </div>
                              )}
                            </td>
                            <td className="py-2.5 pr-3 text-zinc-300">
                              {sub.attemptCount}
                            </td>
                            <td className="py-2.5 pr-3">
                              {sub.executionId ? (
                                <Link
                                  href={`/workflows/${selectedTrigger.workflowId}`}
                                  className="font-mono text-[#F7B267] hover:underline"
                                >
                                  #{sub.executionId}
                                </Link>
                              ) : (
                                <span className="text-zinc-500">—</span>
                              )}
                            </td>
                            <td className="py-2.5 text-zinc-400">
                              {formatTs(sub.submittedAt)}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}

                {submissionsTotalPages > 1 && (
                  <div className="flex items-center justify-between pt-2 text-xs text-zinc-400">
                    <button
                      type="button"
                      disabled={submissionsPage === 0}
                      onClick={() =>
                        setSubmissionsPage((p) => Math.max(0, p - 1))
                      }
                      className="rounded border border-[#243656] px-2.5 py-1 disabled:opacity-40"
                    >
                      Previous
                    </button>
                    <span>
                      Page {submissionsPage + 1} of {submissionsTotalPages}
                    </span>
                    <button
                      type="button"
                      disabled={submissionsPage + 1 >= submissionsTotalPages}
                      onClick={() => setSubmissionsPage((p) => p + 1)}
                      className="rounded border border-[#243656] px-2.5 py-1 disabled:opacity-40"
                    >
                      Next
                    </button>
                  </div>
                )}
              </div>
            ) : (
              <p className="py-8 text-center text-xs text-zinc-400">
                Select a form trigger to inspect its submission history.
              </p>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
