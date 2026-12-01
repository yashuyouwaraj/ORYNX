import type { ObservabilityOverview } from "@/types/observability";
import type { DashboardSummary, PlatformHealth, Workflow } from "@/types/workflow";
import { sanitizeDisplayText } from "@/utils/workflowDetailHelpers";

export interface PlatformServiceNode {
  id: string;
  name: string;
  role: string;
  healthStatus: string;
  telemetryStatus: string;
}

export interface WorkloadSegment {
  key: string;
  label: string;
  count: number;
  percent: number;
  colorClass: string;
  dotClass: string;
}

export type WorkloadSortKey = "id-desc" | "name-asc" | "started-desc";

export const WORKLOAD_STATUS_TABS = ["RUNNING", "PAUSED", "FAILED"] as const;
export type WorkloadStatusTab = (typeof WORKLOAD_STATUS_TABS)[number];

export function buildPlatformServiceInventory(
  health: PlatformHealth | null,
  overview: ObservabilityOverview | null,
): PlatformServiceNode[] {
  const byName = new Map<string, PlatformServiceNode>();

  if (health) {
    const entries: Array<{ id: string; name: string; role: string; status?: string }> = [
      { id: "gateway", name: "api-gateway", role: "Edge routing & JWT validation", status: health.gateway },
      { id: "orchestrator", name: "orchestrator-service", role: "DAG scheduling, outbox & admission", status: health.orchestrator },
      { id: "planning", name: "planning-service", role: "AI workflow planning", status: health.planning },
    ];
    for (const entry of entries) {
      if (!entry.status) continue;
      byName.set(entry.name, {
        id: entry.id,
        name: entry.name,
        role: entry.role,
        healthStatus: entry.status.toUpperCase(),
        telemetryStatus: "UNAVAILABLE",
      });
    }
  }

  if (overview && Array.isArray(overview.services)) {
    for (const svc of overview.services) {
      const existing = byName.get(svc.name);
      if (existing) {
        existing.telemetryStatus = svc.telemetryStatus || "UNKNOWN";
        if (svc.role) existing.role = svc.role;
      } else {
        byName.set(svc.name, {
          id: svc.name,
          name: svc.name,
          role: svc.role || "Platform service",
          healthStatus: "REPORTED",
          telemetryStatus: svc.telemetryStatus || "UNKNOWN",
        });
      }
    }
  }

  return Array.from(byName.values());
}

export function countHealthyPlatformServices(
  health: PlatformHealth | null,
): { upCount: number; totalKnown: number } | null {
  if (!health) return null;
  const statuses = [health.gateway, health.orchestrator, health.planning].filter(
    (s): s is string => typeof s === "string" && s.trim() !== "",
  );
  if (statuses.length === 0) return null;
  const upCount = statuses.filter((s) => s.toUpperCase() === "UP").length;
  return { upCount, totalKnown: statuses.length };
}

export function computeWorkloadDistribution(
  summary: DashboardSummary | null,
): WorkloadSegment[] | null {
  if (!summary) return null;
  const total = summary.totalWorkflows;
  const pct = (count: number) =>
    total > 0 ? Math.round((count / total) * 1000) / 10 : 0;

  return [
    {
      key: "RUNNING",
      label: "Running",
      count: summary.runningWorkflows,
      percent: pct(summary.runningWorkflows),
      colorClass: "bg-[#5C85A6]",
      dotClass: "bg-[#7BA6C9]",
    },
    {
      key: "PAUSED",
      label: "Paused",
      count: summary.pausedWorkflows,
      percent: pct(summary.pausedWorkflows),
      colorClass: "bg-[#D6A35D]",
      dotClass: "bg-[#E4B87A]",
    },
    {
      key: "CREATED",
      label: "Created / Queued",
      count: summary.createdWorkflows,
      percent: pct(summary.createdWorkflows),
      colorClass: "bg-[#2F8F83]",
      dotClass: "bg-[#4FB8A9]",
    },
    {
      key: "COMPLETED",
      label: "Completed",
      count: summary.completedWorkflows,
      percent: pct(summary.completedWorkflows),
      colorClass: "bg-[#3D9970]",
      dotClass: "bg-[#5CC293]",
    },
    {
      key: "FAILED",
      label: "Failed",
      count: summary.failedWorkflows,
      percent: pct(summary.failedWorkflows),
      colorClass: "bg-[#D96C6C]",
      dotClass: "bg-[#E88B8B]",
    },
    {
      key: "CANCELLED",
      label: "Cancelled",
      count: summary.cancelledWorkflows,
      percent: pct(summary.cancelledWorkflows),
      colorClass: "bg-[#525B66]",
      dotClass: "bg-[#737D88]",
    },
  ];
}

export function filterAndSortWorkload(
  workflows: Workflow[],
  searchQuery: string,
  sortKey: WorkloadSortKey,
): Workflow[] {
  const q = searchQuery.trim().toLowerCase();
  const filtered = q
    ? workflows.filter(
        (wf) =>
          String(wf.id).includes(q) ||
          `#${wf.id}`.includes(q) ||
          wf.name.toLowerCase().includes(q) ||
          (wf.goal ?? "").toLowerCase().includes(q),
      )
    : workflows;

  const sorted = [...filtered];
  sorted.sort((a, b) => {
    switch (sortKey) {
      case "name-asc":
        return a.name.localeCompare(b.name, undefined, { sensitivity: "base" });
      case "started-desc": {
        const aS = a.startedAt ?? -1;
        const bS = b.startedAt ?? -1;
        if (bS !== aS) return bS - aS;
        return b.id - a.id;
      }
      case "id-desc":
      default:
        return b.id - a.id;
    }
  });
  return sorted;
}

export function sanitizeHealthReason(reason?: string | null): string {
  if (!reason || reason.trim() === "") return "No diagnostic note reported.";
  return sanitizeDisplayText(reason);
}

export function formatFreshnessTime(epochMs: number | null): string {
  if (epochMs === null || !Number.isFinite(epochMs)) return "Never";
  return new Date(epochMs).toLocaleTimeString(undefined, {
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}
