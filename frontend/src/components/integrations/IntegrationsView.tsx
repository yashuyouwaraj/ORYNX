"use client";

import Button from "@mui/material/Button";
import {
  AlertTriangle,
  ArrowUpRight,
  CheckCircle2,
  Globe,
  Info,
  KeyRound,
  Layers,
  Plug,
  Search,
  Server,
  ShieldCheck,
  Webhook,
  X,
} from "lucide-react";
import Link from "next/link";
import { useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { EmptyState } from "@/components/ui/StateViews";
import {
  INTEGRATION_AVAILABILITIES,
  INTEGRATION_CAPABILITIES,
  INTEGRATION_CATEGORIES,
  INTERNAL_INFRASTRUCTURE_NOTES,
} from "@/data/integrationsCatalog";
import { getTenantSecrets } from "@/services/api";
import type {
  IntegrationAvailability,
  IntegrationCapability,
  IntegrationCategory,
} from "@/types/integration";
import type { SecretMetadata } from "@/types/organization";
import {
  filterIntegrations,
  isOperationalAvailability,
  summarizeIntegrationCatalog,
} from "@/utils/integrationHelpers";
import {
  extractHttpStatus,
  sanitizeDisplayText,
} from "@/utils/organizationHelpers";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

function availabilityBadgeClass(availability: IntegrationAvailability): string {
  switch (availability) {
    case "Available":
    case "Configurable":
      return "border-[#F59E3F]/60 bg-[#F59E3F]/15 text-[#F7B267]";
    case "Supported via HTTP":
      return "border-[#F7B267]/45 bg-[#12203A] text-[#F7B267]";
    case "Planned":
      return "border-[#D6A35D]/45 bg-[#D6A35D]/10 text-[#E4B87A]";
    case "Not implemented":
      return "border-[#344D78] bg-[#070E1B] text-[#9FB1CA]";
  }
}

export default function IntegrationsView() {
  const [search, setSearch] = useState("");
  const [category, setCategory] = useState<IntegrationCategory | "ALL">("ALL");
  const [availability, setAvailability] = useState<
    IntegrationAvailability | "ALL"
  >("ALL");
  const [selectedId, setSelectedId] = useState<string>(
    INTEGRATION_CAPABILITIES[0]?.id ?? "",
  );

  // Live Tenant Secrets metadata (keys only; values never exist on client)
  const [secretsState, setSecretsState] = useState<{
    resolvedToken: string;
    items: SecretMetadata[];
    error: string | null;
  }>({
    resolvedToken: "",
    items: [],
    error: null,
  });

  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener("focus", onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener("focus", onStoreChange);
      };
    },
    () => readAuthToken() ?? "",
    () => "",
  );

  useEffect(() => {
    let cancelled = false;
    if (!authToken) {
      return;
    }

    getTenantSecrets(authToken)
      .then((data) => {
        if (cancelled) return;
        setSecretsState({
          resolvedToken: authToken,
          items: Array.isArray(data) ? data : [],
          error: null,
        });
      })
      .catch((err) => {
        if (cancelled) return;
        const status = extractHttpStatus(err);
        let message: string;
        if (status === 401) {
          message =
            "Session expired (401). Sign in again to inspect Tenant Secrets metadata.";
        } else if (status === 403) {
          message =
            "Access denied (403) when reading Tenant Secrets metadata.";
        } else {
          message =
            err instanceof Error
              ? sanitizeDisplayText(err.message)
              : "Failed to load Tenant Secrets metadata.";
        }
        setSecretsState({
          resolvedToken: authToken,
          items: [],
          error: message,
        });
      });

    return () => {
      cancelled = true;
    };
  }, [authToken]);

  const secretsLoading = Boolean(
    authToken && secretsState.resolvedToken !== authToken,
  );
  const secrets =
    authToken && secretsState.resolvedToken === authToken
      ? secretsState.items
      : [];
  const secretsError =
    authToken && secretsState.resolvedToken === authToken
      ? secretsState.error
      : null;

  const summary = useMemo(
    () => summarizeIntegrationCatalog(INTEGRATION_CAPABILITIES),
    [],
  );

  const filtered = useMemo(
    () =>
      filterIntegrations(
        INTEGRATION_CAPABILITIES,
        search,
        category,
        availability,
      ),
    [search, category, availability],
  );

  const selectedCapability: IntegrationCapability | null = useMemo(() => {
    if (filtered.length === 0) return null;
    return (
      filtered.find((item) => item.id === selectedId) ?? filtered[0] ?? null
    );
  }, [filtered, selectedId]);

  const hasFilters =
    search.trim() !== "" || category !== "ALL" || availability !== "ALL";

  const clearFilters = () => {
    setSearch("");
    setCategory("ALL");
    setAvailability("ALL");
  };

  return (
    <div className="space-y-4">
      <PageHeader
        breadcrumbs={[{ label: "OrynX", href: "/" }, { label: "Integrations" }]}
        title="Integrations & External Connectivity"
        subtitle="Verified external integration capabilities, HTTP_CALL execution boundaries, outbound webhooks, and connector roadmap"
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <span className="rounded border border-[#F59E3F]/60 bg-[#F59E3F]/15 px-2.5 py-1 font-mono text-[11px] text-[#F7B267]">
              {summary.operational} operational
            </span>
            <span className="rounded border border-[#D6A35D]/45 bg-[#D6A35D]/10 px-2.5 py-1 font-mono text-[11px] text-[#E4B87A]">
              {summary.planned} planned
            </span>
            <span className="rounded border border-[#243656] bg-[#12203A] px-2.5 py-1 font-mono text-[11px] text-[#9FB1CA]">
              {summary.notImplemented} not implemented
            </span>
          </div>
        }
      />

      {/* Architecture Disclosure Banner */}
      <div className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]">
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
        <p className="leading-relaxed">
          <span className="font-medium text-[#F1F5FA]">
            Architecture transparency:
          </span>{" "}
          OrynX executes external integrations through SSRF-hardened{" "}
          <span className="font-mono text-[#F1F5FA]">HTTP_CALL</span> workflow
          tasks and tenant-scoped credentials in{" "}
          <span className="font-mono text-[#F1F5FA]">/api/v1/secrets</span>.
          Native OAuth flows, third-party SDK connectors, and inbound webhook
          triggers are not implemented.
        </p>
      </div>

      {/* Tenant Secrets Readiness Bar (real metadata only, no values) */}
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs">
        <div className="flex items-center gap-2 text-[#9FB1CA]">
          <KeyRound className="h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
          {!authToken ? (
            <span>
              Sign in to view configured{" "}
              <span className="font-mono text-[#F1F5FA]">Tenant Secrets</span>{" "}
              key names.
            </span>
          ) : secretsLoading ? (
            <span>Loading Tenant Secrets metadata…</span>
          ) : secretsError ? (
            <span className="text-[#E4B87A]">{secretsError}</span>
          ) : (
            <span>
              <span className="font-mono font-semibold text-[#F1F5FA]">
                {secrets.length}
              </span>{" "}
              tenant secret{secrets.length === 1 ? "" : "s"} configured for{" "}
              <span className="font-mono text-[#F1F5FA]">
                {"{{secret:KEY}}"}
              </span>{" "}
              resolution
              {secrets.length > 0 && (
                <span className="ml-1.5 font-mono text-[11px] text-[#7489A8]">
                  (
                  {secrets
                    .map((s) => sanitizeDisplayText(s.secretKey))
                    .slice(0, 4)
                    .join(", ")}
                  {secrets.length > 4 ? `, +${secrets.length - 4} more` : ""})
                </span>
              )}
            </span>
          )}
        </div>
        <Link
          href="/organization"
          className="inline-flex items-center gap-1 rounded border border-[#243656] bg-[#12203A] px-2.5 py-1 text-[11px] font-medium text-[#F7B267] transition-colors hover:border-[#F59E3F] hover:text-[#F1F5FA]"
        >
          Manage Tenant Secrets
          <ArrowUpRight className="h-3 w-3" />
        </Link>
      </div>

      {/* Search & Filters */}
      <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#243656] bg-[#0C1628] p-3">
        <div className="relative min-w-[200px] flex-1">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#7489A8]" />
          <input
            type="text"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="Search capabilities, services, or task types…"
            aria-label="Search integrations"
            className="h-8 w-full rounded-md border border-[#243656] bg-[#12203A] pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
          />
        </div>

        <select
          aria-label="Filter integrations by category"
          value={category}
          onChange={(e) =>
            setCategory(e.target.value as IntegrationCategory | "ALL")
          }
          className="h-8 rounded-md border border-[#243656] bg-[#12203A] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="ALL">All categories</option>
          {INTEGRATION_CATEGORIES.map((cat) => (
            <option key={cat} value={cat}>
              {cat}
            </option>
          ))}
        </select>

        <select
          aria-label="Filter integrations by availability"
          value={availability}
          onChange={(e) =>
            setAvailability(e.target.value as IntegrationAvailability | "ALL")
          }
          className="h-8 rounded-md border border-[#243656] bg-[#12203A] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="ALL">All statuses</option>
          {INTEGRATION_AVAILABILITIES.map((avail) => (
            <option key={avail} value={avail}>
              {avail}
            </option>
          ))}
        </select>

        {hasFilters && (
          <Button
            variant="outlined"
            size="small"
            onClick={clearFilters}
            startIcon={<X className="h-3.5 w-3.5" />}
          >
            Clear
          </Button>
        )}
      </div>

      {/* Catalog + Detail Split */}
      <div className="grid grid-cols-1 gap-4 lg:grid-cols-12">
        {/* Left: Integration Cards */}
        <section className="space-y-2.5 lg:col-span-5">
          {filtered.length === 0 ? (
            <EmptyState
              title="No matching integrations"
              description="Try adjusting your search query, category, or availability filter."
              action={
                <Button variant="outlined" size="small" onClick={clearFilters}>
                  Reset Filters
                </Button>
              }
            />
          ) : (
            filtered.map((item) => {
              const isSelected = selectedCapability?.id === item.id;
              return (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => setSelectedId(item.id)}
                  aria-pressed={isSelected}
                  className={`w-full rounded-lg border p-3.5 text-left transition-colors ${
                    isSelected
                      ? "border-[#F59E3F] bg-[#12203A]"
                      : "border-[#243656] bg-[#0C1628] hover:border-[#344D78] hover:bg-[#12203A]/60"
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <p className="truncate text-sm font-semibold text-[#F1F5FA]">
                        {item.name}
                      </p>
                      <p className="mt-0.5 text-[11px] text-[#9FB1CA]">
                        {item.category} · {item.capabilityType}
                      </p>
                    </div>
                    <span
                      className={`shrink-0 rounded border px-1.5 py-0.5 font-mono text-[10px] ${availabilityBadgeClass(
                        item.availability,
                      )}`}
                    >
                      {item.availability}
                    </span>
                  </div>
                  <p className="mt-2 line-clamp-2 text-xs leading-relaxed text-[#9FB1CA]">
                    {item.description}
                  </p>
                  {item.taskType && (
                    <div className="mt-2.5 flex items-center gap-1.5">
                      <span className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] text-[#F7B267]">
                        taskType: {item.taskType}
                      </span>
                    </div>
                  )}
                </button>
              );
            })
          )}
        </section>

        {/* Right: Integration Detail Panel */}
        <section className="lg:col-span-7">
          {selectedCapability ? (
            <div className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
              <SectionHeader
                title={selectedCapability.name}
                subtitle={`${selectedCapability.category} · ${selectedCapability.capabilityType}`}
                actions={
                  <div className="flex items-center gap-2">
                    <span
                      className={`rounded border px-2 py-0.5 font-mono text-[11px] ${availabilityBadgeClass(
                        selectedCapability.availability,
                      )}`}
                    >
                      {selectedCapability.availability}
                    </span>
                    {selectedCapability.primaryAction && (
                      <Link
                        href={selectedCapability.primaryAction.href}
                        className="inline-flex items-center gap-1 rounded bg-[#F59E3F] px-2.5 py-1 text-xs font-medium text-[#070E1B] transition-colors hover:bg-[#FFA94D]"
                      >
                        {selectedCapability.primaryAction.label}
                        <ArrowUpRight className="h-3.5 w-3.5" />
                      </Link>
                    )}
                  </div>
                }
              />

              <p className="text-xs leading-relaxed text-[#9FB1CA]">
                {selectedCapability.description}
              </p>

              {/* Configuration & Auth Metadata */}
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div className="rounded-md border border-[#243656] bg-[#12203A] p-3">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    {selectedCapability.category === "Webhooks" ? (
                      <Webhook className="h-3.5 w-3.5 text-[#F7B267]" />
                    ) : (
                      <Globe className="h-3.5 w-3.5 text-[#F7B267]" />
                    )}
                    Configuration Method
                  </p>
                  <p className="mt-1.5 text-xs text-[#F1F5FA]">
                    {selectedCapability.configMethod}
                  </p>
                </div>

                <div className="rounded-md border border-[#243656] bg-[#12203A] p-3">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    <KeyRound className="h-3.5 w-3.5 text-[#F7B267]" />
                    Authentication
                  </p>
                  <p className="mt-1.5 text-xs text-[#F1F5FA]">
                    {selectedCapability.authRequirement}
                  </p>
                </div>
              </div>

              {/* Supported Capabilities */}
              {selectedCapability.supportedFeatures.length > 0 && (
                <div className="space-y-1.5">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    <CheckCircle2 className="h-3.5 w-3.5 text-[#F7B267]" />
                    {isOperationalAvailability(selectedCapability.availability)
                      ? "Supported Capabilities"
                      : "Available Workarounds"}
                  </p>
                  <ul className="space-y-1 rounded-md border border-[#243656] bg-[#12203A] p-3 text-xs text-[#F1F5FA]">
                    {selectedCapability.supportedFeatures.map((feat) => (
                      <li key={feat} className="flex items-start gap-2">
                        <span className="mt-1.5 h-1 w-1 shrink-0 rounded-full bg-[#F7B267]" />
                        <span>{feat}</span>
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              {/* Security Boundaries */}
              {selectedCapability.securityNotes.length > 0 && (
                <div className="space-y-1.5">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    <ShieldCheck className="h-3.5 w-3.5 text-[#F7B267]" />
                    Security Boundaries
                  </p>
                  <ul className="space-y-1 rounded-md border border-[#243656] bg-[#12203A] p-3 text-xs text-[#9FB1CA]">
                    {selectedCapability.securityNotes.map((note) => (
                      <li key={note} className="flex items-start gap-2">
                        <span className="mt-1.5 h-1 w-1 shrink-0 rounded-full bg-[#F59E3F]" />
                        <span>{note}</span>
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              {/* Limitations */}
              {selectedCapability.limitations.length > 0 && (
                <div className="space-y-1.5">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    <AlertTriangle className="h-3.5 w-3.5 text-[#E4B87A]" />
                    Limitations & Gaps
                  </p>
                  <ul className="space-y-1 rounded-md border border-[#D6A35D]/35 bg-[#D6A35D]/5 p-3 text-xs text-[#E4B87A]">
                    {selectedCapability.limitations.map((lim) => (
                      <li key={lim} className="flex items-start gap-2">
                        <span className="mt-1.5 h-1 w-1 shrink-0 rounded-full bg-[#D6A35D]" />
                        <span>{lim}</span>
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              {/* Sanitized Example Config (only for supported capabilities) */}
              {selectedCapability.exampleConfig && (
                <div className="space-y-1.5">
                  <p className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                    <Layers className="h-3.5 w-3.5 text-[#F7B267]" />
                    {selectedCapability.exampleConfig.title}
                  </p>
                  <pre className="overflow-x-auto rounded-md border border-[#243656] bg-[#070E1B] p-3 font-mono text-[11px] leading-relaxed text-[#F1F5FA]">
                    {JSON.stringify(
                      selectedCapability.exampleConfig.payload,
                      null,
                      2,
                    )}
                  </pre>
                </div>
              )}
            </div>
          ) : (
            <EmptyState
              title="Select an integration capability"
              description="Choose an item from the catalog to inspect supported capabilities, security boundaries, and limitations."
              icon={<Plug className="h-4 w-4" />}
            />
          )}
        </section>
      </div>

      {/* Internal Infrastructure Boundary Reference */}
      <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <SectionHeader
          title="Internal Platform Infrastructure (Not External Integrations)"
          subtitle="Core OrynX runtime dependencies — isolated from user workflow connectors"
        />
        <div className="mt-3 grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-4">
          {INTERNAL_INFRASTRUCTURE_NOTES.map((infra) => (
            <div
              key={infra.component}
              className="rounded-md border border-[#243656] bg-[#12203A] p-3"
            >
              <div className="flex items-center justify-between gap-2">
                <span className="flex items-center gap-1.5 text-xs font-semibold text-[#F1F5FA]">
                  <Server className="h-3.5 w-3.5 text-[#7489A8]" />
                  {infra.component}
                </span>
                <span className="rounded border border-[#344D78] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] text-[#7489A8]">
                  Internal
                </span>
              </div>
              <p className="mt-1.5 text-[11px] leading-relaxed text-[#9FB1CA]">
                {infra.role}
              </p>
            </div>
          ))}
        </div>
      </section>
    </div>
  );
}
