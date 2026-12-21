"use client";

import { useEffect, useState } from "react";
import Button from "@mui/material/Button";
import { API_BASE_URL } from "@/services/api";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { EmptyState, ErrorState, LoadingSkeleton } from "@/components/ui/StateViews";

interface GitHubDelivery {
  id: number;
  triggerId: number;
  deliveryId: string;
  eventType: string;
  requestTimestamp: number;
  status: "ACCEPTED" | "CLAIMED" | "DISPATCHED" | "DUPLICATE" | "FAILED" | "REJECTED";
  executionId?: number | null;
  failureReason?: string | null;
  receivedAt: number;
  maxAttempts: number;
  attemptCount: number;
  nextAttemptAt?: number;
}

interface GitHubDeliveryRow {
  id: number;
  triggerKey: string;
  deliveryId: string;
  repository: string;
  issueReference: string;
  pullRequestNumber?: string;
  pullRequestTitle?: string;
  pullRequestBranch?: string;
  pullRequestMerged?: boolean;
  eventType: string;
  status: string;
  receivedAt: number;
  attemptCount: number;
  maxAttempts?: number;
  executionId?: number | null;
}

export default function GitHubDeliveryHistoryView() {
  const [deliveries, setDeliveries] = useState<GitHubDelivery[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const fetchDeliveries = async (triggerId = 0) => {
    setLoading(true);
    setError(null);
    try {
      const url = triggerId > 0
        ? `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/deliveries?page=0&size=50`
        : `${API_BASE_URL}/api/v1/webhooks/triggers/deliveries?page=0&size=50`;
      const response = await fetch(url, {
        credentials: "include",
      });
      if (!response.ok) {
        const text = await response.text();
        throw new Error(`Failed to fetch deliveries: ${response.status} ${text}`);
      }
      const data = await response.json() as {
        deliveries?: Array<{
          id: number;
          triggerId: number;
          deliveryId: string;
          eventType: string;
          requestTimestamp: number;
          status: GitHubDelivery["status"];
          executionId?: number | null;
          failureReason?: string | null;
          receivedAt: number;
          maxAttempts?: number;
          attemptCount?: number;
          nextAttemptAt?: number;
        }>;
      };
      // Transform to match our GitHubDelivery interface
      const transformed: GitHubDelivery[] = (data.deliveries || []).map((d) => ({
        id: d.id,
        triggerId: d.triggerId,
        deliveryId: d.deliveryId,
        eventType: d.eventType,
        requestTimestamp: d.requestTimestamp,
        status: d.status,
        executionId: d.executionId,
        failureReason: d.failureReason,
        receivedAt: d.receivedAt,
        maxAttempts: d.maxAttempts || 5,
        attemptCount: d.attemptCount || 0,
        nextAttemptAt: d.nextAttemptAt,
      }));
      setDeliveries(transformed);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : "Failed to fetch deliveries");
    } finally {
      setLoading(false);
    }
  };

  // Effect to fetch deliveries on mount
  useEffect(() => {
    const timer = window.setTimeout(() => {
      void fetchDeliveries();
    }, 0);
    return () => window.clearTimeout(timer);
  }, []);

  if (loading) {
    return <LoadingSkeleton rows={4} height={50} />;
  }

  if (error) {
    return <ErrorState title={"Failed to load delivery history"} message={error} onRetry={() => fetchDeliveries()} />;
  }

  if (deliveries.length === 0) {
    return (
      <EmptyState
        title="No Deliveries"
        description="GitHub webhook deliveries will appear here after events are processed."
        action={
          <Button
            variant="outlined"
            onClick={() => fetchDeliveries()}
            sx={{ mt: 2 }}
          >
            Refresh
          </Button>
        }
      />
    );
  }

  // Transform deliveries for display
  const deliveryRows: GitHubDeliveryRow[] = deliveries.map((d) => {
    const repoMatch = d.deliveryId?.match(/^github-[0-9]+/) || [];
    const repoName = repoMatch[0] ? repoMatch[0] : "unknown";

    // Determine display text for event type
    const eventTypeDisplay = d.eventType === 'issues.closed' ? 'Closed'
             : d.eventType === 'pull_request.closed' ? 'Closed (PR)'
             : 'Opened';

    // Extract pull request reference from delivery ID
    let pullRef = "";
    const pullNumMatch = d.deliveryId?.match(/pull[#](\d+)/i) || [];
    if (pullNumMatch[1]) {
      pullRef = `#${pullNumMatch[1]}`;
    } else if (d.eventType === 'pull_request.opened' || d.eventType === 'pull_request.closed') {
      pullRef = "PR #";
    }

    // Determine if pull request was merged (for closed events)
    let pullRequestMerged = false;
    if (d.eventType === 'pull_request.closed') {
      pullRequestMerged = d.deliveryId?.includes('merged') || false;
    }

    return {
      id: d.id,
      triggerKey: `github-${d.triggerId}`,
      deliveryId: d.deliveryId,
      repository: repoName,
      issueReference: "",
      pullRequestNumber: pullRef,
      pullRequestTitle: d.eventType === 'pull_request.opened' ? "Pull request opened" : undefined,
      pullRequestBranch: undefined,
      pullRequestMerged: pullRequestMerged,
      eventType: d.eventType,
      eventTypeDisplay,
      status: d.status,
      receivedAt: d.receivedAt,
      attemptCount: d.attemptCount,
      executionId: d.executionId,
    };
  });

  return (
    <div className="space-y-6">
      <div className="overflow-x-auto">
        <table className="w-full rounded-lg border border-[#243656] bg-[#070E1B]">
          <thead>
            <tr className="border-b border-[#243656]">
              <th className="text-[11px] text-zinc-400 p-4">Event</th>
              <th className="text-[11px] text-zinc-400 p-4 w-32">Repository</th>
              <th className="text-[11px] text-zinc-400 p-4">Issue / PR</th>
              <th className="text-[11px] text-zinc-400 p-4">Event</th>
              <th className="text-[11px] text-zinc-400 p-4">Status</th>
              <th className="text-[11px] text-zinc-400 p-4">Received</th>
              <th className="text-[11px] text-zinc-400 p-4">Attempts</th>
              <th className="text-[11px] text-zinc-400 p-4 text-right">Execution</th>
              <th className="text-[11px] text-zinc-400 p-4 text-right">Pull Request</th>
            </tr>
          </thead>
          <tbody>
            {deliveryRows.map((row) => (
              <tr
                key={row.id}
                className={
                  "border-b border-[#243656] hover:bg-[#081424] transition-colors"
                }
              >
                <td className="text-[12px] p-4 whitespace-nowrap">
                  <code className="text-[11px] text-[#E5E7EB]">{row.deliveryId}</code>
                </td>
                <td className="text-[12px] p-4 whitespace-nowrap">
                  <span className="text-[11px] text-[#9FB1CA]">{row.repository}</span>
                </td>
                <td className="text-[12px] p-4 whitespace-nowrap">
                  {row.issueReference}
                  {row.pullRequestNumber !== "" && row.pullRequestNumber !== undefined ? (
                    <span className="text-[11px] ml-2 text-[#9FB1CA]">({row.pullRequestNumber})</span>
                  ) : ""}
                </td>
                <td className="text-[12px] p-4 whitespace-nowrap">
                  <span className="text-[11px] text-[#9FB1CA]">{row.eventType}</span>
                </td>
                <td className="text-[12px] p-4">
                  <StatusBadge status={row.status} />
                </td>
                <td className="text-[12px] p-4">
                  <span className="text-[11px] text-[#6B7280]">
                    {new Date(row.receivedAt).toLocaleString()}
                  </span>
                </td>
                <td className="text-[12px] p-4">
                  <span className="text-[11px] text-[#6B7280]">{row.attemptCount}/{row.maxAttempts}</span>
                </td>
                <td className="text-[12px] p-4 text-right">
                  {row.executionId !== null ? (
                    <a
                      href={`/workflows/executions/${row.executionId}`}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="text-[11px] text-[#F59E3F] hover:underline"
                    >
                      #{row.executionId}
                    </a>
                  ) : (
                    <span className="text-[11px] text-[#4A5568]">—</span>
                  )}
                </td>
                <td className="text-[12px] p-4 text-right">
                  {row.pullRequestMerged !== undefined ? (
                    <span className={`text-[11px] ${row.pullRequestMerged ? "text-green-400" : "text-red-400"}`}>
                      {row.pullRequestMerged ? "merged" : "unmerged"}
                    </span>
                  ) : (
                    <span className="text-[11px] text-[#6B7280]">{row.pullRequestNumber}</span>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {deliveries.length > 0 && (
        <EmptyState
          title="No Linked Executions"
          description="Successful dispatches will link to workflow executions here."
        />
      )}
    </div>
  );
}