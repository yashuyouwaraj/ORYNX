"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  CheckCircle2,
  Database,
  Info,
  Plus,
  RefreshCw,
  Search,
  Tag,
  Trash2,
  X,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import SemanticMemorySearchPanel from "@/components/memory/SemanticMemorySearchPanel";
import { EmptyState } from "@/components/ui/StateViews";
import { AUTH_CHANGED_EVENT, getStoredAuthToken } from "@/lib/auth/session";
import {
  formatMemoryValuePreview,
  isDottedMemoryKey,
  validateUpsertMemoryForm,
} from "@/lib/memory/helpers";
import {
  deleteMemoryEntry,
  getMemoryEntriesPage,
  lookupMemoryEntry,
  upsertMemoryEntry,
} from "@/services/api";
import type { MemoryEntry, MemoryScope } from "@/types/memory";
import { extractHttpStatus } from "@/utils/organizationHelpers";

const SCOPES: MemoryScope[] = ["ORG", "WORKFLOW", "AGENT", "EXECUTION"];

function scopeBadgeClass(scope: MemoryScope): string {
  switch (scope) {
    case "ORG":
      return "border-teal-500/40 bg-teal-500/12 text-teal-300";
    case "WORKFLOW":
      return "border-sky-500/40 bg-sky-500/12 text-sky-300";
    case "AGENT":
      return "border-violet-500/40 bg-violet-500/12 text-violet-300";
    case "EXECUTION":
      return "border-amber-500/40 bg-amber-500/12 text-amber-300";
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

export default function MemoryExplorerView() {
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

  // List & filter state
  const [entries, setEntries] = useState<MemoryEntry[]>([]);
  const [scopeFilter, setScopeFilter] = useState<"ALL" | MemoryScope>("ALL");
  const [scopeKeyFilter, setScopeKeyFilter] = useState("");
  const [tagFilter, setTagFilter] = useState("");
  const [agentFilter, setAgentFilter] = useState("");
  const [keyPrefixFilter, setKeyPrefixFilter] = useState("");
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [refreshNonce, setRefreshNonce] = useState(0);

  // Lookup state
  const [lookupScope, setLookupScope] = useState<MemoryScope>("ORG");
  const [lookupScopeKey, setLookupScopeKey] = useState("");
  const [lookupKey, setLookupKey] = useState("");
  const [lookupResult, setLookupResult] = useState<MemoryEntry | null>(null);
  const [lookupError, setLookupError] = useState<string | null>(null);
  const [lookingUp, setLookingUp] = useState(false);

  // Upsert form state
  const [showUpsertForm, setShowUpsertForm] = useState(false);
  const [formScope, setFormScope] = useState<MemoryScope>("ORG");
  const [formScopeKey, setFormScopeKey] = useState("");
  const [formMemoryKey, setFormMemoryKey] = useState("");
  const [formValueText, setFormValueText] = useState('{\n  "region": "us-east-1"\n}');
  const [formTagsText, setFormTagsText] = useState("");
  const [formSourceAgentKey, setFormSourceAgentKey] = useState("");
  const [formSourceExecutionId, setFormSourceExecutionId] = useState("");
  const [formTtlSeconds, setFormTtlSeconds] = useState("");
  const [formExpectedVersion, setFormExpectedVersion] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Action feedback
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);

  const refreshEntries = useCallback(() => {
    setRefreshNonce((n) => n + 1);
  }, []);

  useEffect(() => {
    if (!authToken) return;
    let cancelled = false;
    Promise.resolve()
      .then(() => {
        if (!cancelled) {
          setLoading(true);
          setLoadError(null);
        }
        return getMemoryEntriesPage(
          {
            scope: scopeFilter === "ALL" ? undefined : scopeFilter,
            scopeKey: scopeKeyFilter.trim() || undefined,
            tag: tagFilter.trim() || undefined,
            sourceAgentKey: agentFilter.trim() || undefined,
            keyPrefix: keyPrefixFilter.trim() || undefined,
            page,
            size: 20,
          },
          authToken,
        );
      })
      .then((res) => {
        if (cancelled) return;
        setEntries(res.content);
        setTotalPages(res.totalPages ?? 0);
        setSelectedId((prev) => {
          if (prev !== null && res.content.some((e) => e.id === prev)) {
            return prev;
          }
          return res.content[0]?.id ?? null;
        });
      })
      .catch((err) => {
        if (cancelled) return;
        const status = extractHttpStatus(err);
        if (status === 401) {
          setLoadError("Your session has expired. Please sign in again.");
        } else {
          setLoadError(
            err instanceof Error
              ? err.message
              : "Failed to load organizational memory entries.",
          );
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [
    authToken,
    scopeFilter,
    scopeKeyFilter,
    tagFilter,
    agentFilter,
    keyPrefixFilter,
    page,
    refreshNonce,
  ]);

  const selectedEntry = useMemo(
    () => entries.find((e) => e.id === selectedId) ?? lookupResult,
    [entries, selectedId, lookupResult],
  );

  const openUpsertFromEntry = (entry: MemoryEntry) => {
    setFormScope(entry.scope);
    setFormScopeKey(entry.scopeKey);
    setFormMemoryKey(entry.memoryKey);
    setFormValueText(formatMemoryValuePreview(entry.value));
    setFormTagsText((entry.tags ?? []).join(", "));
    setFormSourceAgentKey(entry.sourceAgentKey ?? "");
    setFormSourceExecutionId(
      entry.sourceExecutionId != null ? String(entry.sourceExecutionId) : "",
    );
    setFormTtlSeconds("");
    setFormExpectedVersion(String(entry.version));
    setFormError(null);
    setShowUpsertForm(true);
  };

  const handleUpsert = async (e: React.FormEvent) => {
    e.preventDefault();
    setFormError(null);
    setActionError(null);
    setActionSuccess(null);

    const validated = validateUpsertMemoryForm({
      scope: formScope,
      scopeKey: formScopeKey,
      memoryKey: formMemoryKey,
      valueText: formValueText,
      tagsText: formTagsText,
      sourceAgentKey: formSourceAgentKey,
      sourceExecutionId: formSourceExecutionId,
      ttlSeconds: formTtlSeconds,
      expectedVersion: formExpectedVersion,
    });
    if (!validated.ok) {
      setFormError(validated.error);
      return;
    }

    setSubmitting(true);
    try {
      const saved = await upsertMemoryEntry(validated.payload, authToken);
      setShowUpsertForm(false);
      setSelectedId(saved.id);
      setLookupResult(null);
      setActionSuccess(
        `Saved ${saved.scope}/${saved.scopeKey}:${saved.memoryKey} (v${saved.version}).`,
      );
      refreshEntries();
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 409) {
        setFormError(
          "Version conflict (409): this entry was modified concurrently. Refresh and retry with the latest version.",
        );
      } else if (status === 404) {
        setFormError(
          "Referenced workflow, execution, or agent was not found in your tenant.",
        );
      } else {
        setFormError(
          err instanceof Error ? err.message : "Failed to upsert memory entry.",
        );
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleLookup = async (e: React.FormEvent) => {
    e.preventDefault();
    setLookupError(null);
    if (!lookupKey.trim()) {
      setLookupError("Enter a memoryKey to look up.");
      return;
    }
    setLookingUp(true);
    try {
      const found = await lookupMemoryEntry(
        lookupScope,
        lookupKey,
        lookupScopeKey || undefined,
        authToken,
      );
      setLookupResult(found);
      setSelectedId(found.id);
    } catch (err) {
      setLookupResult(null);
      const status = extractHttpStatus(err);
      if (status === 404) {
        setLookupError("No active memory entry found for that scope and key.");
      } else {
        setLookupError(
          err instanceof Error ? err.message : "Lookup failed.",
        );
      }
    } finally {
      setLookingUp(false);
    }
  };

  const handleDelete = async (entry: MemoryEntry) => {
    setActionError(null);
    setActionSuccess(null);
    try {
      await deleteMemoryEntry(entry.id, authToken);
      if (lookupResult?.id === entry.id) setLookupResult(null);
      setActionSuccess(
        `Deleted ${entry.scope}/${entry.scopeKey}:${entry.memoryKey}.`,
      );
      refreshEntries();
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to delete memory entry.",
      );
    }
  };

  if (!authToken) {
    return (
      <div className="mx-auto max-w-6xl space-y-6 p-6">
        <PageHeader
          title="Memory Explorer"
          subtitle="Browse and manage tenant-isolated shared organizational memory across ORG, WORKFLOW, AGENT, and EXECUTION scopes."
        />
        <EmptyState
          icon={<Database className="h-6 w-6 text-[#9FB1CA]" />}
          title="Sign in required"
          description="Authenticate to browse and manage shared organizational memory."
          action={
            <Link
              href="/login"
              className="inline-flex items-center rounded-md border border-[#F59E3F] bg-[#F59E3F]/15 px-3 py-1.5 text-xs font-medium text-[#F7B267] hover:bg-[#F59E3F]/25"
            >
              Sign in
            </Link>
          }
        />
      </div>
    );
  }

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6">
      <PageHeader
        title="Memory Explorer"
        subtitle="Tenant-isolated shared organizational memory backing {{memory.<path>}} workflow execution snapshots."
        actions={
          <div className="flex items-center gap-2">
            <Button
              size="small"
              variant="outlined"
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              onClick={refreshEntries}
              disabled={loading}
            >
              Refresh
            </Button>
            <Button
              size="small"
              variant="contained"
              startIcon={
                showUpsertForm ? (
                  <X className="h-3.5 w-3.5" />
                ) : (
                  <Plus className="h-3.5 w-3.5" />
                )
              }
              onClick={() => {
                setShowUpsertForm((v) => !v);
                setFormError(null);
              }}
            >
              {showUpsertForm ? "Cancel" : "Upsert Entry"}
            </Button>
          </div>
        }
      />

      <SemanticMemorySearchPanel authToken={authToken} />

      {actionSuccess && (
        <div className="flex items-center justify-between rounded-md border border-emerald-500/35 bg-emerald-500/10 px-4 py-2.5 text-xs text-emerald-300">
          <span className="flex items-center gap-2">
            <CheckCircle2 className="h-4 w-4 shrink-0" />
            {actionSuccess}
          </span>
          <button
            type="button"
            onClick={() => setActionSuccess(null)}
            className="text-emerald-200/70 hover:text-emerald-200"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {(loadError || actionError) && (
        <div className="flex items-center justify-between rounded-md border border-rose-500/35 bg-rose-500/10 px-4 py-2.5 text-xs text-rose-300">
          <span className="flex items-center gap-2">
            <AlertCircle className="h-4 w-4 shrink-0" />
            {loadError ?? actionError}
          </span>
          <button
            type="button"
            onClick={() => {
              setLoadError(null);
              setActionError(null);
            }}
            className="text-rose-200/70 hover:text-rose-200"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {showUpsertForm && (
        <form
          onSubmit={handleUpsert}
          className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold text-[#F1F5FA]">
              Upsert Memory Entry
            </h2>
            <span className="font-mono text-[11px] text-[#9FB1CA]">
              PUT /api/v1/memory
            </span>
          </div>

          {formError && (
            <div className="rounded border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-300">
              {formError}
            </div>
          )}

          <div className="grid grid-cols-1 gap-4 md:grid-cols-3">
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Scope *
              </label>
              <select
                value={formScope}
                onChange={(e) => setFormScope(e.target.value as MemoryScope)}
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              >
                {SCOPES.map((s) => (
                  <option key={s} value={s}>
                    {s}
                  </option>
                ))}
              </select>
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Scope Key {formScope === "ORG" ? "(defaults to 'default')" : "*"}
              </label>
              <input
                type="text"
                value={formScopeKey}
                onChange={(e) => setFormScopeKey(e.target.value)}
                placeholder={
                  formScope === "ORG"
                    ? "default"
                    : formScope === "AGENT"
                      ? "agent-key"
                      : "numeric ID"
                }
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Memory Key *
              </label>
              <input
                type="text"
                value={formMemoryKey}
                onChange={(e) => setFormMemoryKey(e.target.value)}
                placeholder="env"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                required
              />
            </div>
          </div>

          {isDottedMemoryKey(formMemoryKey) && (
            <div className="flex items-center gap-2 rounded border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
              <Info className="h-3.5 w-3.5 shrink-0" />
              Dotted keys work for REST storage/lookup, but DAG{" "}
              <code className="font-mono">{`{{memory.<path>}}`}</code> navigates
              dot-free top-level keys (e.g. key <code className="font-mono">env</code>{" "}
              with nested JSON).
            </div>
          )}

          <div>
            <label className="mb-1 block text-xs text-[#9FB1CA]">
              Value JSON * (max 16 KB, secrets & sensitive keys rejected)
            </label>
            <textarea
              rows={4}
              value={formValueText}
              onChange={(e) => setFormValueText(e.target.value)}
              className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              required
            />
          </div>

          <div className="grid grid-cols-1 gap-4 md:grid-cols-4">
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Tags (comma-separated)
              </label>
              <input
                type="text"
                value={formTagsText}
                onChange={(e) => setFormTagsText(e.target.value)}
                placeholder="infra, prod"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                TTL Seconds (optional)
              </label>
              <input
                type="number"
                min={1}
                value={formTtlSeconds}
                onChange={(e) => setFormTtlSeconds(e.target.value)}
                placeholder="3600"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Source Agent Key (optional)
              </label>
              <input
                type="text"
                value={formSourceAgentKey}
                onChange={(e) => setFormSourceAgentKey(e.target.value)}
                placeholder="research-agent"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Expected Version (CAS, optional)
              </label>
              <input
                type="number"
                min={0}
                value={formExpectedVersion}
                onChange={(e) => setFormExpectedVersion(e.target.value)}
                placeholder="0"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
          </div>

          <div className="flex justify-end gap-2">
            <Button
              size="small"
              variant="outlined"
              onClick={() => setShowUpsertForm(false)}
            >
              Cancel
            </Button>
            <Button
              size="small"
              type="submit"
              variant="contained"
              disabled={submitting}
            >
              {submitting ? "Saving..." : "Save Memory Entry"}
            </Button>
          </div>
        </form>
      )}

      {/* Filter & Direct Lookup Bar */}
      <div className="space-y-3 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xs text-[#9FB1CA]">Scope:</span>
          {(["ALL", ...SCOPES] as const).map((sc) => (
            <button
              key={sc}
              type="button"
              onClick={() => {
                setScopeFilter(sc);
                setPage(0);
              }}
              className={`rounded px-2.5 py-1 text-xs font-medium transition ${
                scopeFilter === sc
                  ? "border border-[#F59E3F]/60 bg-[#F59E3F]/20 text-[#F7B267]"
                  : "border border-transparent text-[#9FB1CA] hover:bg-[#1F242B] hover:text-[#F1F5FA]"
              }`}
            >
              {sc}
            </button>
          ))}
        </div>

        <div className="grid grid-cols-1 gap-3 md:grid-cols-4">
          <input
            type="text"
            value={scopeKeyFilter}
            onChange={(e) => {
              setScopeKeyFilter(e.target.value);
              setPage(0);
            }}
            placeholder="Filter scopeKey (e.g. default or workflowId)"
            className="rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
          />
          <input
            type="text"
            value={keyPrefixFilter}
            onChange={(e) => {
              setKeyPrefixFilter(e.target.value);
              setPage(0);
            }}
            placeholder="Filter keyPrefix"
            className="rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
          />
          <input
            type="text"
            value={tagFilter}
            onChange={(e) => {
              setTagFilter(e.target.value);
              setPage(0);
            }}
            placeholder="Filter tag"
            className="rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
          />
          <input
            type="text"
            value={agentFilter}
            onChange={(e) => {
              setAgentFilter(e.target.value);
              setPage(0);
            }}
            placeholder="Filter sourceAgentKey"
            className="rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
          />
        </div>

        {/* Exact Lookup */}
        <form
          onSubmit={handleLookup}
          className="flex flex-wrap items-center gap-2 border-t border-[#243656] pt-3"
        >
          <span className="text-xs font-medium text-[#9FB1CA]">
            Exact lookup:
          </span>
          <select
            value={lookupScope}
            onChange={(e) => setLookupScope(e.target.value as MemoryScope)}
            className="rounded border border-[#243656] bg-[#0F1317] px-2 py-1 font-mono text-xs text-[#F1F5FA]"
          >
            {SCOPES.map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </select>
          <input
            type="text"
            value={lookupScopeKey}
            onChange={(e) => setLookupScopeKey(e.target.value)}
            placeholder="scopeKey (optional for ORG)"
            className="w-44 rounded border border-[#243656] bg-[#0F1317] px-2.5 py-1 font-mono text-xs text-[#F1F5FA]"
          />
          <input
            type="text"
            value={lookupKey}
            onChange={(e) => setLookupKey(e.target.value)}
            placeholder="memoryKey"
            className="w-44 rounded border border-[#243656] bg-[#0F1317] px-2.5 py-1 font-mono text-xs text-[#F1F5FA]"
          />
          <Button
            size="small"
            type="submit"
            variant="outlined"
            startIcon={<Search className="h-3.5 w-3.5" />}
            disabled={lookingUp}
          >
            {lookingUp ? "Looking up..." : "Lookup"}
          </Button>
          {lookupError && (
            <span className="text-xs text-rose-300">{lookupError}</span>
          )}
        </form>
      </div>

      {/* Master-Detail Content */}
      {loading && entries.length === 0 ? (
        <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-8 text-center text-xs text-[#9FB1CA]">
          Loading organizational memory entries...
        </div>
      ) : entries.length === 0 && !lookupResult ? (
        <EmptyState
          icon={<Database className="h-6 w-6 text-[#9FB1CA]" />}
          title="No active memory entries"
          description="Upsert an ORG, WORKFLOW, AGENT, or EXECUTION memory entry to share structured context across workflows."
          action={
            <Button
              size="small"
              variant="contained"
              startIcon={<Plus className="h-3.5 w-3.5" />}
              onClick={() => setShowUpsertForm(true)}
            >
              Upsert Entry
            </Button>
          }
        />
      ) : (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
          {/* Left: Entry List */}
          <div className="space-y-2 lg:col-span-5">
            {entries.map((entry) => {
              const selected = entry.id === selectedEntry?.id;
              return (
                <button
                  key={entry.id}
                  type="button"
                  onClick={() => {
                    setSelectedId(entry.id);
                    setLookupResult(null);
                  }}
                  className={`w-full rounded-lg border p-3.5 text-left transition ${
                    selected
                      ? "border-[#F59E3F] bg-[#1B2228]"
                      : "border-[#243656] bg-[#0C1628] hover:border-[#444C56] hover:bg-[#1B2026]"
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <div className="truncate font-mono text-sm font-medium text-[#F1F5FA]">
                        {entry.memoryKey}
                      </div>
                      <div className="mt-0.5 truncate font-mono text-xs text-[#9FB1CA]">
                        scopeKey: {entry.scopeKey} · v{entry.version}
                      </div>
                    </div>
                    <span
                      className={`shrink-0 rounded border px-2 py-0.5 font-mono text-[10px] font-semibold ${scopeBadgeClass(entry.scope)}`}
                    >
                      {entry.scope}
                    </span>
                  </div>
                  {entry.tags?.length > 0 && (
                    <div className="mt-2 flex flex-wrap gap-1">
                      {entry.tags.map((t) => (
                        <span
                          key={t}
                          className="inline-flex items-center gap-1 rounded bg-[#0F1317] px-1.5 py-0.5 font-mono text-[10px] text-[#9FB1CA]"
                        >
                          <Tag className="h-2.5 w-2.5" />
                          {t}
                        </span>
                      ))}
                    </div>
                  )}
                </button>
              );
            })}

            {totalPages > 1 && (
              <div className="flex items-center justify-between pt-2 text-xs text-[#9FB1CA]">
                <Button
                  size="small"
                  variant="outlined"
                  disabled={page === 0}
                  onClick={() => setPage((p) => Math.max(0, p - 1))}
                >
                  Previous
                </Button>
                <span>
                  Page {page + 1} of {totalPages}
                </span>
                <Button
                  size="small"
                  variant="outlined"
                  disabled={page + 1 >= totalPages}
                  onClick={() => setPage((p) => p + 1)}
                >
                  Next
                </Button>
              </div>
            )}
          </div>

          {/* Right: Entry Detail */}
          <div className="lg:col-span-7">
            {selectedEntry ? (
              <div className="space-y-5 rounded-lg border border-[#243656] bg-[#0C1628] p-5">
                <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[#243656] pb-4">
                  <div>
                    <div className="flex items-center gap-2">
                      <h3 className="font-mono text-base font-semibold text-[#F1F5FA]">
                        {selectedEntry.memoryKey}
                      </h3>
                      <span
                        className={`rounded border px-2 py-0.5 font-mono text-[10px] font-semibold ${scopeBadgeClass(selectedEntry.scope)}`}
                      >
                        {selectedEntry.scope}
                      </span>
                    </div>
                    <p className="mt-1 font-mono text-xs text-[#9FB1CA]">
                      scopeKey: {selectedEntry.scopeKey} · id: #{selectedEntry.id} ·
                      version: v{selectedEntry.version}
                    </p>
                  </div>
                  <div className="flex items-center gap-2">
                    <Button
                      size="small"
                      variant="outlined"
                      onClick={() => openUpsertFromEntry(selectedEntry)}
                    >
                      Edit / Upsert
                    </Button>
                    <Button
                      size="small"
                      color="error"
                      variant="outlined"
                      startIcon={<Trash2 className="h-3.5 w-3.5" />}
                      onClick={() => handleDelete(selectedEntry)}
                    >
                      Delete
                    </Button>
                  </div>
                </div>

                <div>
                  <h4 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[#9FB1CA]">
                    Stored JSON Value
                  </h4>
                  <pre className="max-h-72 overflow-auto rounded border border-[#243656] bg-[#0F1317] p-3.5 font-mono text-xs text-[#C9D1D9]">
                    {formatMemoryValuePreview(selectedEntry.value)}
                  </pre>
                </div>

                <div className="grid grid-cols-2 gap-4 text-xs">
                  <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                    <div className="text-[#9FB1CA]">Source Agent</div>
                    <div className="mt-1 font-mono text-[#F1F5FA]">
                      {selectedEntry.sourceAgentKey ?? "—"}
                    </div>
                  </div>
                  <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                    <div className="text-[#9FB1CA]">Source Execution</div>
                    <div className="mt-1 font-mono text-[#F1F5FA]">
                      {selectedEntry.sourceExecutionId != null
                        ? `#${selectedEntry.sourceExecutionId}`
                        : "—"}
                    </div>
                  </div>
                  <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                    <div className="text-[#9FB1CA]">Updated</div>
                    <div className="mt-1 font-mono text-[#F1F5FA]">
                      {formatTs(selectedEntry.updatedAt)}
                    </div>
                  </div>
                  <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                    <div className="text-[#9FB1CA]">Expires At</div>
                    <div className="mt-1 font-mono text-[#F1F5FA]">
                      {formatTs(selectedEntry.expiresAt)}
                    </div>
                  </div>
                </div>

                <div>
                  <h4 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[#9FB1CA]">
                    Tags
                  </h4>
                  {selectedEntry.tags?.length ? (
                    <div className="flex flex-wrap gap-1.5">
                      {selectedEntry.tags.map((tag) => (
                        <span
                          key={tag}
                          className="rounded border border-[#F59E3F]/40 bg-[#F59E3F]/10 px-2 py-0.5 font-mono text-xs text-[#F7B267]"
                        >
                          {tag}
                        </span>
                      ))}
                    </div>
                  ) : (
                    <p className="text-xs text-[#9FB1CA]">No tags assigned.</p>
                  )}
                </div>
              </div>
            ) : (
              <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-8 text-center text-xs text-[#9FB1CA]">
                Select a memory entry to inspect details.
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
