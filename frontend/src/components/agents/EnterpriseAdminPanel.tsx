"use client";

import { Building2, ShieldCheck } from "lucide-react";

import type {
  EnterpriseAuditEvent,
  EnterpriseOrg,
  EnterprisePolicy,
  EnterpriseUsageSummary,
} from "@/types/enterprise";

interface EnterpriseAdminPanelProps {
  org: EnterpriseOrg | null;
  policy: EnterprisePolicy | null;
  usage: EnterpriseUsageSummary | null;
  auditEvents: EnterpriseAuditEvent[];
  loading?: boolean;
  error?: string | null;
  forbidden?: boolean;
}

export default function EnterpriseAdminPanel({
  org,
  policy,
  usage,
  auditEvents,
  loading = false,
  error = null,
  forbidden = false,
}: EnterpriseAdminPanelProps) {
  return (
    <section
      data-testid="enterprise-admin-panel"
      className="rounded-xl border border-zinc-800 bg-zinc-950/70 p-4 space-y-3"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2 text-xs font-semibold text-zinc-100">
          <Building2 className="h-4 w-4 text-emerald-400" />
          Enterprise Administration
          {org && (
            <span className="text-zinc-400 font-normal">
              · {org.displayName} ({org.orgKey})
            </span>
          )}
        </div>
        {org && (
          <span
            className={`rounded border px-2 py-0.5 text-[10px] font-medium ${
              org.status === "ACTIVE"
                ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
                : "border-red-500/40 bg-red-500/10 text-red-300"
            }`}
          >
            {org.status}
          </span>
        )}
      </div>

      {loading ? (
        <div className="text-[11px] text-zinc-500">
          Loading enterprise configuration...
        </div>
      ) : forbidden ? (
        <div className="rounded border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-300">
          Insufficient organization permissions to view this administration
          panel.
        </div>
      ) : error ? (
        <div className="rounded border border-red-500/30 bg-red-500/10 px-2.5 py-1.5 text-[11px] text-red-300">
          {error}
        </div>
      ) : !org ? (
        <div className="text-[11px] text-zinc-500">
          No organization selected yet.
        </div>
      ) : (
        <div className="space-y-3 text-[11px]">
          {policy && (
            <div className="flex flex-wrap items-center gap-1.5 text-[10px] text-zinc-300">
              <ShieldCheck className="h-3.5 w-3.5 text-indigo-400" />
              <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                Providers: {policy.allowedProviders.join(", ") || "none"}
              </span>
              <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                Max Context: {policy.maxContextTokens}
              </span>
              <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                Daily Budget: {policy.dailyTokenBudget} tokens
              </span>
              {policy.httpAllowedPorts && (
                <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                  HTTP Ports: {policy.httpAllowedPorts.join(", ") || "none"}
                </span>
              )}
              {typeof policy.httpRequireApprovalMutating === "boolean" && (
                <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                  HTTP Mutating Approval:{" "}
                  {policy.httpRequireApprovalMutating ? "Required" : "Exempt"}
                </span>
              )}
              {policy.httpAllowedDomains && policy.httpAllowedDomains.length > 0 && (
                <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5">
                  HTTP Domains: {policy.httpAllowedDomains.join(", ")}
                </span>
              )}
            </div>
          )}

          {usage && (
            <div className="flex flex-wrap gap-1.5 text-[10px]">
              <span className="rounded border border-sky-500/30 bg-sky-500/10 px-2 py-0.5 text-sky-300">
                {usage.totalRecords} calls ({usage.failedRecords} failed)
              </span>
              <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5 text-zinc-300">
                {usage.totalPromptTokens + usage.totalCompletionTokens} tokens
              </span>
              <span className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5 text-zinc-400">
                Est. ${usage.estimatedCostUsd.toFixed(4)}
                {usage.costIsEstimatedOnly ? " (estimated)" : ""}
              </span>
            </div>
          )}

          <div className="space-y-1 border-t border-zinc-800/80 pt-2">
            <div className="font-medium text-zinc-400">
              Enterprise Audit ({auditEvents.length})
            </div>
            {auditEvents.length === 0 ? (
              <div className="text-zinc-500">No audit events recorded yet.</div>
            ) : (
              <ul className="max-h-32 space-y-1 overflow-y-auto text-zinc-300">
                {auditEvents.map((ev) => (
                  <li
                    key={ev.id}
                    className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-900/70 px-2 py-1"
                  >
                    <span>
                      <strong>{ev.action}</strong> · {ev.resourceType}
                      {ev.resourceId ? `:${ev.resourceId}` : ""} ({ev.outcome})
                    </span>
                    <span className="text-[10px] text-zinc-500">
                      {ev.actorRole ?? "USER"} #{ev.userId}
                    </span>
                  </li>
                ))}
              </ul>
            )}
          </div>
        </div>
      )}
    </section>
  );
}
