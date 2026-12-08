"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Skeleton from "@mui/material/Skeleton";
import {
  Ban,
  Cpu,
  Plus,
  RefreshCw,
  Search,
  ShieldAlert,
  X,
} from "lucide-react";
import Link from "next/link";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";

import AppShell from "@/components/shell/AppShell";
import { EmptyState, ErrorState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  AUTH_CHANGED_EVENT,
  decodeJwtProfile,
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";
import {
  CAPABILITY_EXECUTION_TYPES,
  formatCapabilityJson,
  isAdminRole,
  MAX_CAPABILITY_DESCRIPTION_LENGTH,
  MAX_DEPRECATION_REASON_LENGTH,
  normalizeCategoryFilter,
  validateDeprecateCapabilityReason,
  validateRegisterCapabilityForm,
} from "@/lib/capabilities/helpers";
import {
  deprecateCapability,
  getCapabilitiesPage,
  registerCapability,
} from "@/services/api";
import type {
  Capability,
  CapabilityStatus,
  RegisterCapabilityPayload,
} from "@/types/capability";

const INITIAL_REGISTER_FORM: RegisterCapabilityPayload = {
  capabilityKey: "",
  version: "1.0.0",
  displayName: "",
  description: "",
  category: "INTEGRATION",
  executionType: "HTTP_CALL",
  inputSchemaJson: "",
  outputSchemaJson: "",
  metadataJson: "",
};

export default function CapabilitiesView() {
  const token = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getStoredAuthToken(),
    () => null,
  );
  const [capabilities, setCapabilities] = useState<Capability[]>([]);
  const [selected, setSelected] = useState<Capability | null>(null);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);

  const [searchQuery, setSearchQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<"ALL" | CapabilityStatus>("ALL");
  const [categoryFilter, setCategoryFilter] = useState("");

  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [isUnauthenticated, setIsUnauthenticated] = useState(false);

  // Admin register modal
  const [registerOpen, setRegisterOpen] = useState(false);
  const [registerForm, setRegisterForm] = useState<RegisterCapabilityPayload>(
    INITIAL_REGISTER_FORM,
  );
  const [registerSubmitting, setRegisterSubmitting] = useState(false);
  const [registerError, setRegisterError] = useState<string | null>(null);

  // Admin deprecate modal
  const [deprecateTarget, setDeprecateTarget] = useState<Capability | null>(null);
  const [deprecateReason, setDeprecateReason] = useState("");
  const [deprecateSubmitting, setDeprecateSubmitting] = useState(false);
  const [deprecateError, setDeprecateError] = useState<string | null>(null);

  const authProfile = useMemo(() => decodeJwtProfile(token), [token]);
  const isAdmin = useMemo(() => isAdminRole(authProfile.role), [authProfile.role]);
  const categoryState = useMemo(
    () => normalizeCategoryFilter(categoryFilter),
    [categoryFilter],
  );
  const requestIdRef = useRef(0);

  const loadCapabilities = useCallback(async () => {
    const requestId = ++requestIdRef.current;
    const activeToken = getActiveAuthToken(token ?? getStoredAuthToken());

    if (!activeToken) {
      setIsUnauthenticated(true);
      setCapabilities([]);
      setSelected(null);
      setTotalPages(0);
      setTotalElements(0);
      setLoading(false);
      setError("Authentication required to inspect the Capability Registry.");
      return;
    }

    if (categoryState.error) {
      setLoading(false);
      return;
    }

    setLoading(true);
    setError(null);
    setIsUnauthenticated(false);

    try {
      const pageData = await getCapabilitiesPage(
        {
          status: statusFilter === "ALL" ? undefined : statusFilter,
          category: categoryState.value,
          q: searchQuery.trim() || undefined,
          page,
          size: 20,
        },
        activeToken,
      );
      if (requestId !== requestIdRef.current) {
        return;
      }
      setCapabilities(pageData.content);
      setTotalPages(pageData.totalPages ?? 0);
      setTotalElements(pageData.totalElements ?? pageData.content.length);
      setSelected((prev) => {
        if (!prev) return pageData.content[0] ?? null;
        return (
          pageData.content.find(
            (c) =>
              c.capabilityKey === prev.capabilityKey &&
              c.version === prev.version,
          ) ??
          pageData.content[0] ??
          null
        );
      });
    } catch (err) {
      if (requestId !== requestIdRef.current) {
        return;
      }
      const status = (err as { status?: number })?.status;
      if (status === 401) {
        setIsUnauthenticated(true);
      }
      setError(
        err instanceof Error ? err.message : "Failed to load capabilities.",
      );
    } finally {
      if (requestId === requestIdRef.current) {
        setLoading(false);
      }
    }
  }, [token, statusFilter, categoryState.value, categoryState.error, searchQuery, page]);

  useEffect(() => {
    const delayMs = searchQuery.trim() || categoryFilter.trim() ? 180 : 0;
    const timer = window.setTimeout(() => {
      void loadCapabilities();
    }, delayMs);
    return () => window.clearTimeout(timer);
  }, [loadCapabilities, searchQuery, categoryFilter]);

  const handleRegisterSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setRegisterError(null);

    const validationError = validateRegisterCapabilityForm(registerForm);
    if (validationError) {
      setRegisterError(validationError);
      return;
    }

    const activeToken = getStoredAuthToken();
    if (!activeToken) {
      setRegisterError("You must be signed in as ADMIN to register capabilities.");
      return;
    }

    setRegisterSubmitting(true);
    try {
      const created = await registerCapability(
        {
          ...registerForm,
          capabilityKey: registerForm.capabilityKey.trim().toLowerCase(),
          version: registerForm.version.trim(),
          displayName: registerForm.displayName.trim(),
          description: registerForm.description?.trim() || undefined,
          category: registerForm.category.trim().toUpperCase(),
          executionType: registerForm.executionType.trim().toUpperCase(),
          inputSchemaJson: registerForm.inputSchemaJson?.trim() || undefined,
          outputSchemaJson: registerForm.outputSchemaJson?.trim() || undefined,
          metadataJson: registerForm.metadataJson?.trim() || undefined,
        },
        activeToken,
      );
      setRegisterOpen(false);
      setRegisterForm(INITIAL_REGISTER_FORM);
      setSelected(created);
      await loadCapabilities();
    } catch (err) {
      setRegisterError(
        err instanceof Error ? err.message : "Failed to register capability.",
      );
    } finally {
      setRegisterSubmitting(false);
    }
  };

  const handleDeprecateSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!deprecateTarget) return;
    setDeprecateError(null);

    const reasonError = validateDeprecateCapabilityReason(deprecateReason);
    if (reasonError) {
      setDeprecateError(reasonError);
      return;
    }
    const reason = deprecateReason.trim();

    const activeToken = getStoredAuthToken();
    if (!activeToken) {
      setDeprecateError("You must be signed in as ADMIN to deprecate capabilities.");
      return;
    }

    setDeprecateSubmitting(true);
    try {
      const updated = await deprecateCapability(
        deprecateTarget.capabilityKey,
        deprecateTarget.version,
        { reason },
        activeToken,
      );
      setDeprecateTarget(null);
      setDeprecateReason("");
      setSelected(updated);
      await loadCapabilities();
    } catch (err) {
      setDeprecateError(
        err instanceof Error ? err.message : "Failed to deprecate capability.",
      );
    } finally {
      setDeprecateSubmitting(false);
    }
  };

  return (
    <AppShell
      headerActions={
        <div className="flex items-center gap-2">
          <Button
            size="small"
            variant="outlined"
            startIcon={<RefreshCw className="h-3.5 w-3.5" />}
            onClick={() => void loadCapabilities()}
          >
            Refresh
          </Button>
          {isAdmin && (
            <Button
              size="small"
              variant="contained"
              startIcon={<Plus className="h-3.5 w-3.5" />}
              onClick={() => {
                setRegisterError(null);
                setRegisterOpen(true);
              }}
            >
              Register Capability
            </Button>
          )}
        </div>
      }
    >
      <div className="mx-auto max-w-[1440px] space-y-5 p-4 md:p-6">
        {/* Header Banner */}
        <div className="flex flex-col justify-between gap-3 rounded-lg border border-[#243656] bg-[#0C1628] p-4 sm:flex-row sm:items-center">
          <div className="flex items-start gap-3">
            <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-md border border-[#243656] bg-[#12203A] text-[#F7B267]">
              <Cpu className="h-4 w-4" aria-hidden="true" />
            </div>
            <div>
              <h2 className="text-sm font-semibold text-[#F1F5FA]">
                Platform Capability Registry
              </h2>
              <p className="mt-0.5 text-xs text-[#9FB1CA]">
                Discover versioned capabilities, inspect input/output contracts,
                and bind compatible runtime handlers in the Workflow Designer.
              </p>
            </div>
          </div>
          <div className="flex items-center gap-2 text-xs text-[#9FB1CA]">
            <span className="rounded border border-[#243656] bg-[#070E1B] px-2.5 py-1 font-mono">
              {totalElements} {totalElements === 1 ? "entry" : "entries"}
            </span>
            {!isAdmin && token && (
              <span className="rounded border border-[#243656] bg-[#070E1B] px-2.5 py-1 text-[11px] text-zinc-400">
                Read-only (ADMIN required to register/deprecate)
              </span>
            )}
          </div>
        </div>

        {/* Filters */}
        <div className="grid grid-cols-1 gap-3 rounded-lg border border-[#243656] bg-[#0C1628] p-3 md:grid-cols-4">
          <div className="relative md:col-span-2">
            <Search
              className="pointer-events-none absolute left-2.5 top-2.5 h-3.5 w-3.5 text-zinc-500"
              aria-hidden="true"
            />
            <input
              type="search"
              aria-label="Search capabilities"
              value={searchQuery}
              onChange={(e) => {
                setPage(0);
                setSearchQuery(e.target.value);
              }}
              placeholder="Search by capability key or display name..."
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none"
            />
          </div>

          <select
            aria-label="Filter by status"
            value={statusFilter}
            onChange={(e) => {
              setPage(0);
              setStatusFilter(e.target.value as "ALL" | CapabilityStatus);
            }}
            className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
          >
            <option value="ALL">All statuses</option>
            <option value="ACTIVE">ACTIVE only</option>
            <option value="DEPRECATED">DEPRECATED only</option>
          </select>

          <div>
            <input
              type="text"
              aria-label="Filter by category"
              aria-invalid={Boolean(categoryState.error)}
              value={categoryFilter}
              onChange={(e) => {
                setPage(0);
                setCategoryFilter(e.target.value);
              }}
              placeholder="Category (e.g. INTEGRATION)"
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs uppercase text-[#F1F5FA] placeholder:normal-case placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none"
            />
            {categoryState.error && (
              <p className="mt-1 text-[10px] text-amber-300">
                {categoryState.error}
              </p>
            )}
          </div>
        </div>

        {/* Error / Auth Prompt */}
        {error && (
          <div className="space-y-2">
            <ErrorState
              title={
                isUnauthenticated
                  ? "Sign in required"
                  : "Failed to load Capability Registry"
              }
              message={error}
              onRetry={() => void loadCapabilities()}
            />
            {isUnauthenticated && (
              <div className="flex items-center gap-2 text-xs text-[#9FB1CA]">
                <Link
                  href="/login"
                  className="font-medium text-[#F7B267] hover:underline"
                >
                  Sign in to view capabilities
                </Link>
              </div>
            )}
          </div>
        )}

        {/* Loading */}
        {loading && (
          <div className="grid grid-cols-1 gap-4 lg:grid-cols-3">
            <div className="space-y-2 lg:col-span-2">
              <Skeleton variant="rounded" height={64} />
              <Skeleton variant="rounded" height={64} />
              <Skeleton variant="rounded" height={64} />
            </div>
            <Skeleton variant="rounded" height={240} />
          </div>
        )}

        {/* Empty */}
        {!loading && !error && capabilities.length === 0 && (
          <EmptyState
            title="No capabilities registered"
            description={
              isAdmin
                ? "The capability catalog is empty or no entries match your filters. Register a capability to get started."
                : "No registered capabilities match your current filters."
            }
            action={
              isAdmin ? (
                <Button
                  size="small"
                  variant="contained"
                  startIcon={<Plus className="h-3.5 w-3.5" />}
                  onClick={() => {
                    setRegisterError(null);
                    setRegisterOpen(true);
                  }}
                >
                  Register Capability
                </Button>
              ) : undefined
            }
          />
        )}

        {/* Catalog List + Detail Panel */}
        {!loading && !error && capabilities.length > 0 && (
          <div className="grid grid-cols-1 gap-4 lg:grid-cols-3">
            <div className="space-y-2 lg:col-span-2">
              {capabilities.map((cap) => {
                const isSelected =
                  selected?.capabilityKey === cap.capabilityKey &&
                  selected?.version === cap.version;
                return (
                  <button
                    key={`${cap.capabilityKey}:${cap.version}`}
                    type="button"
                    onClick={() => setSelected(cap)}
                    className={`w-full rounded-lg border p-3.5 text-left transition-colors ${
                      isSelected
                        ? "border-[#F59E3F] bg-[#1C2229]"
                        : "border-[#243656] bg-[#0C1628] hover:border-[#444C56]"
                    }`}
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <span className="font-mono text-xs font-semibold text-[#F1F5FA]">
                          {cap.capabilityKey}
                        </span>
                        <span className="rounded bg-[#12203A] px-1.5 py-0.5 font-mono text-[11px] text-[#F7B267]">
                          v{cap.version}
                        </span>
                      </div>
                      <div className="flex items-center gap-2">
                        <span className="rounded border border-[#243656] bg-[#070E1B] px-2 py-0.5 font-mono text-[10px] text-zinc-300">
                          {cap.executionType}
                        </span>
                        <StatusBadge
                          status={cap.status}
                          tone={cap.status === "ACTIVE" ? "success" : "warning"}
                        />
                      </div>
                    </div>
                    <p className="mt-1.5 text-xs font-medium text-zinc-200">
                      {cap.displayName}
                    </p>
                    {cap.description && (
                      <p className="mt-0.5 line-clamp-2 text-[11px] text-[#9FB1CA]">
                        {cap.description}
                      </p>
                    )}
                    <div className="mt-2 flex items-center gap-3 text-[10px] text-zinc-500">
                      <span>Category: {cap.category}</span>
                      <span>·</span>
                      <span>
                        Updated: {new Date(cap.updatedAt).toLocaleString()}
                      </span>
                    </div>
                  </button>
                );
              })}

              {/* Pagination */}
              {totalPages > 1 && (
                <div className="flex items-center justify-between pt-2 text-xs text-[#9FB1CA]">
                  <span>
                    Page {page + 1} of {totalPages}
                  </span>
                  <div className="flex items-center gap-2">
                    <Button
                      size="small"
                      variant="outlined"
                      disabled={page <= 0}
                      onClick={() => setPage((p) => Math.max(0, p - 1))}
                    >
                      Previous
                    </Button>
                    <Button
                      size="small"
                      variant="outlined"
                      disabled={page + 1 >= totalPages}
                      onClick={() => setPage((p) => p + 1)}
                    >
                      Next
                    </Button>
                  </div>
                </div>
              )}
            </div>

            {/* Detail Inspector */}
            <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
              {selected ? (
                <div className="space-y-4">
                  <div className="flex items-start justify-between gap-2 border-b border-[#243656] pb-3">
                    <div>
                      <p className="font-mono text-xs font-semibold text-[#F7B267]">
                        {selected.capabilityKey}@{selected.version}
                      </p>
                      <h3 className="mt-0.5 text-sm font-semibold text-[#F1F5FA]">
                        {selected.displayName}
                      </h3>
                    </div>
                    <StatusBadge
                      status={selected.status}
                      tone={selected.status === "ACTIVE" ? "success" : "warning"}
                    />
                  </div>

                  {selected.description && (
                    <p className="text-xs leading-relaxed text-[#9FB1CA]">
                      {selected.description}
                    </p>
                  )}

                  <dl className="grid grid-cols-2 gap-2 text-xs">
                    <div className="rounded border border-[#243656] bg-[#070E1B] p-2">
                      <dt className="text-[10px] text-zinc-500">Category</dt>
                      <dd className="mt-0.5 font-mono text-zinc-200">
                        {selected.category}
                      </dd>
                    </div>
                    <div className="rounded border border-[#243656] bg-[#070E1B] p-2">
                      <dt className="text-[10px] text-zinc-500">
                        Execution Type
                      </dt>
                      <dd className="mt-0.5 font-mono text-zinc-200">
                        {selected.executionType}
                      </dd>
                    </div>
                  </dl>

                  {selected.status === "DEPRECATED" && (
                    <div className="rounded-md border border-amber-500/30 bg-amber-500/10 p-2.5 text-xs text-amber-200">
                      <div className="flex items-center gap-1.5 font-medium">
                        <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                        Deprecated
                      </div>
                      {selected.deprecatedReason && (
                        <p className="mt-1 text-[11px]">
                          Reason: {selected.deprecatedReason}
                        </p>
                      )}
                      {selected.deprecatedAt != null && (
                        <p className="mt-0.5 text-[10px] text-amber-300/80">
                          Deprecated at:{" "}
                          {new Date(selected.deprecatedAt).toLocaleString()}
                        </p>
                      )}
                    </div>
                  )}

                  <div>
                    <p className="mb-1 text-[11px] font-medium text-[#9FB1CA]">
                      Input Schema
                    </p>
                    <pre className="max-h-40 overflow-auto rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-zinc-300">
                      {formatCapabilityJson(selected.inputSchemaJson)}
                    </pre>
                  </div>

                  <div>
                    <p className="mb-1 text-[11px] font-medium text-[#9FB1CA]">
                      Output Schema
                    </p>
                    <pre className="max-h-40 overflow-auto rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-zinc-300">
                      {formatCapabilityJson(selected.outputSchemaJson)}
                    </pre>
                  </div>

                  <div>
                    <p className="mb-1 text-[11px] font-medium text-[#9FB1CA]">
                      Metadata
                    </p>
                    <pre className="max-h-32 overflow-auto rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-zinc-300">
                      {formatCapabilityJson(selected.metadataJson)}
                    </pre>
                  </div>

                  {isAdmin && selected.status === "ACTIVE" && (
                    <div className="border-t border-[#243656] pt-3">
                      <Button
                        fullWidth
                        size="small"
                        color="warning"
                        variant="outlined"
                        startIcon={<Ban className="h-3.5 w-3.5" />}
                        onClick={() => {
                          setDeprecateError(null);
                          setDeprecateReason("");
                          setDeprecateTarget(selected);
                        }}
                      >
                        Deprecate Version
                      </Button>
                    </div>
                  )}
                </div>
              ) : (
                <p className="text-xs text-[#9FB1CA]">
                  Select a capability to inspect its contract and schemas.
                </p>
              )}
            </div>
          </div>
        )}
      </div>

      {/* Register Capability Modal (ADMIN) */}
      <Dialog
        open={registerOpen}
        onClose={() => !registerSubmitting && setRegisterOpen(false)}
        maxWidth="sm"
        fullWidth
      >
        <form
          onSubmit={handleRegisterSubmit}
          className="space-y-3 border border-[#243656] bg-[#0F1B30] p-5 text-[#F1F5FA]"
        >
          <div className="flex items-center justify-between border-b border-[#243656] pb-2.5">
            <h3 className="text-sm font-semibold">Register Capability</h3>
            <button
              type="button"
              onClick={() => setRegisterOpen(false)}
              className="text-zinc-400 hover:text-zinc-200"
              aria-label="Close register dialog"
            >
              <X className="h-4 w-4" />
            </button>
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Capability Key
              </label>
              <input
                required
                value={registerForm.capabilityKey}
                onChange={(e) =>
                  setRegisterForm((f) => ({ ...f, capabilityKey: e.target.value }))
                }
                placeholder="http.request"
                className="h-8 w-full rounded border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA]"
              />
            </div>
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Version (Semver)
              </label>
              <input
                required
                value={registerForm.version}
                onChange={(e) =>
                  setRegisterForm((f) => ({ ...f, version: e.target.value }))
                }
                placeholder="1.0.0"
                className="h-8 w-full rounded border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA]"
              />
            </div>
          </div>

          <div>
            <label className="mb-1 block text-[11px] text-[#9FB1CA]">
              Display Name
            </label>
            <input
              required
              maxLength={120}
              value={registerForm.displayName}
              onChange={(e) =>
                setRegisterForm((f) => ({ ...f, displayName: e.target.value }))
              }
              placeholder="Outbound HTTP Request"
              className="h-8 w-full rounded border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA]"
            />
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Category
              </label>
              <input
                required
                value={registerForm.category}
                onChange={(e) =>
                  setRegisterForm((f) => ({ ...f, category: e.target.value }))
                }
                placeholder="INTEGRATION"
                className="h-8 w-full rounded border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA]"
              />
            </div>
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Execution Type
              </label>
              <select
                value={registerForm.executionType}
                onChange={(e) =>
                  setRegisterForm((f) => ({
                    ...f,
                    executionType: e.target.value,
                  }))
                }
                className="h-8 w-full rounded border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA]"
              >
                {CAPABILITY_EXECUTION_TYPES.map((executionType) => (
                  <option key={executionType} value={executionType}>
                    {executionType}
                  </option>
                ))}
              </select>
            </div>
          </div>

          <div>
            <label className="mb-1 block text-[11px] text-[#9FB1CA]">
              Description (optional)
            </label>
            <textarea
              rows={2}
              maxLength={MAX_CAPABILITY_DESCRIPTION_LENGTH}
              value={registerForm.description ?? ""}
              onChange={(e) =>
                setRegisterForm((f) => ({ ...f, description: e.target.value }))
              }
              className="w-full rounded border border-[#243656] bg-[#070E1B] p-2 text-xs text-[#F1F5FA]"
            />
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Input Schema JSON (optional)
              </label>
              <textarea
                rows={3}
                value={registerForm.inputSchemaJson ?? ""}
                onChange={(e) =>
                  setRegisterForm((f) => ({
                    ...f,
                    inputSchemaJson: e.target.value,
                  }))
                }
                placeholder='{"type":"object"}'
                className="w-full rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-[#F1F5FA]"
              />
            </div>
            <div>
              <label className="mb-1 block text-[11px] text-[#9FB1CA]">
                Output Schema JSON (optional)
              </label>
              <textarea
                rows={3}
                value={registerForm.outputSchemaJson ?? ""}
                onChange={(e) =>
                  setRegisterForm((f) => ({
                    ...f,
                    outputSchemaJson: e.target.value,
                  }))
                }
                placeholder='{"type":"object"}'
                className="w-full rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-[#F1F5FA]"
              />
            </div>
          </div>

          <div>
            <label className="mb-1 block text-[11px] text-[#9FB1CA]">
              Metadata JSON (optional)
            </label>
            <textarea
              rows={2}
              value={registerForm.metadataJson ?? ""}
              onChange={(e) =>
                setRegisterForm((f) => ({
                  ...f,
                  metadataJson: e.target.value,
                }))
              }
              placeholder='{"owner":"platform"}'
              className="w-full rounded border border-[#243656] bg-[#070E1B] p-2 font-mono text-[11px] text-[#F1F5FA]"
            />
          </div>

          {registerError && (
            <div
              role="alert"
              className="rounded border border-rose-500/40 bg-rose-500/10 p-2 text-xs text-rose-200"
            >
              {registerError}
            </div>
          )}

          <div className="flex justify-end gap-2 pt-2">
            <Button
              size="small"
              variant="outlined"
              disabled={registerSubmitting}
              onClick={() => setRegisterOpen(false)}
            >
              Cancel
            </Button>
            <Button
              size="small"
              type="submit"
              variant="contained"
              disabled={registerSubmitting}
            >
              {registerSubmitting ? "Registering..." : "Register"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Deprecate Capability Modal (ADMIN) */}
      <Dialog
        open={Boolean(deprecateTarget)}
        onClose={() => !deprecateSubmitting && setDeprecateTarget(null)}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={handleDeprecateSubmit}
          className="space-y-3 border border-[#243656] bg-[#0F1B30] p-5 text-[#F1F5FA]"
        >
          <h3 className="text-sm font-semibold">
            Deprecate {deprecateTarget?.capabilityKey}@{deprecateTarget?.version}
          </h3>
          <div>
            <label className="mb-1 block text-[11px] text-[#9FB1CA]">
              Deprecation Reason
            </label>
            <textarea
              required
              rows={3}
              maxLength={MAX_DEPRECATION_REASON_LENGTH}
              value={deprecateReason}
              onChange={(e) => setDeprecateReason(e.target.value)}
              placeholder="Superseded by newer version..."
              className="w-full rounded border border-[#243656] bg-[#070E1B] p-2 text-xs text-[#F1F5FA]"
            />
          </div>
          {deprecateError && (
            <div
              role="alert"
              className="rounded border border-rose-500/40 bg-rose-500/10 p-2 text-xs text-rose-200"
            >
              {deprecateError}
            </div>
          )}
          <div className="flex justify-end gap-2">
            <Button
              size="small"
              variant="outlined"
              disabled={deprecateSubmitting}
              onClick={() => setDeprecateTarget(null)}
            >
              Cancel
            </Button>
            <Button
              size="small"
              type="submit"
              color="warning"
              variant="contained"
              disabled={deprecateSubmitting}
            >
              {deprecateSubmitting ? "Deprecating..." : "Confirm Deprecate"}
            </Button>
          </div>
        </form>
      </Dialog>
    </AppShell>
  );
}
