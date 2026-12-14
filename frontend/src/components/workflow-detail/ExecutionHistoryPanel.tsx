"use client";

import Button from "@mui/material/Button";
import Table from "@mui/material/Table";
import TableBody from "@mui/material/TableBody";
import TableCell from "@mui/material/TableCell";
import TableHead from "@mui/material/TableHead";
import TableRow from "@mui/material/TableRow";
import { Link2, RefreshCw } from "lucide-react";

import { SectionHeader } from "@/components/ui/SectionHeader";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowExecution } from "@/types/workflow";
import {
  formatDurationMs,
  formatEpochTimestamp,
} from "@/utils/workflowDetailHelpers";

export interface ExecutionHistoryPanelProps {
  executions: WorkflowExecution[];
  loading: boolean;
  error: string | null;
  page: number;
  totalPages: number;
  totalElements: number;
  selectedExecutionId: number | null;
  onSelectExecution: (id: number | null) => void;
  onPageChange: (nextPage: number) => void;
  onRefresh: () => void;
}

export default function ExecutionHistoryPanel({
  executions,
  loading,
  error,
  page,
  totalPages,
  totalElements,
  selectedExecutionId,
  onSelectExecution,
  onPageChange,
  onRefresh,
}: ExecutionHistoryPanelProps) {
  return (
    <div className="space-y-3">
      <SectionHeader
        title="Execution History"
        subtitle={`${totalElements} total executions`}
        actions={
          <Button
            variant="outlined"
            size="small"
            startIcon={<RefreshCw className="h-4 w-4" />}
            onClick={onRefresh}
          >
            Refresh
          </Button>
        }
      />

      {loading ? <LoadingSkeleton rows={5} height={44} /> : null}

      {!loading && error ? (
        <ErrorState
          title="Failed to load execution history"
          message={error}
          onRetry={onRefresh}
        />
      ) : null}

      {!loading && !error && executions.length === 0 ? (
        <EmptyState
          title="No executions yet"
          description="Start an execution from the Run modal to populate history."
        />
      ) : null}

      {!loading && !error && executions.length > 0 ? (
        <>
          <div className="overflow-x-auto rounded-lg border border-[var(--border)]">
            <Table size="small">
              <TableHead>
                <TableRow>
                  <TableCell>ID</TableCell>
                  <TableCell>Status</TableCell>
                  <TableCell>Trigger / Chain</TableCell>
                  <TableCell>Started</TableCell>
                  <TableCell>Duration</TableCell>
                </TableRow>
              </TableHead>
              <TableBody>
                {executions.map((exec) => {
                  const active = exec.id === selectedExecutionId;
                  return (
                    <TableRow
                      key={exec.id}
                      hover
                      selected={active}
                      onClick={() => onSelectExecution(active ? null : exec.id)}
                      sx={{ cursor: "pointer" }}
                    >
                      <TableCell>#{exec.id}</TableCell>
                      <TableCell>
                        <StatusBadge
                          status={exec.status}
                          label={exec.status}
                          size="sm"
                        />
                      </TableCell>
                      <TableCell>
                        <div className="flex flex-col gap-0.5 text-xs">
                          <span className="text-[var(--foreground)]">
                            {exec.triggerSource || "MANUAL"}
                            {typeof exec.chainDepth === "number" && exec.chainDepth > 0 ? ` (depth ${exec.chainDepth})` : ""}
                          </span>
                          {exec.parentExecutionId != null ? (
                            <span className="inline-flex items-center gap-1 text-[var(--muted-foreground)]">
                              <Link2 className="h-3 w-3" />
                              Parent exec #{exec.parentExecutionId}
                            </span>
                          ) : null}
                        </div>
                      </TableCell>
                      <TableCell>{formatEpochTimestamp(exec.startedAt)}</TableCell>
                      <TableCell>{formatDurationMs(exec.startedAt, exec.completedAt)}</TableCell>
                    </TableRow>
                  );
                })}
              </TableBody>
            </Table>
          </div>

          <div className="flex items-center justify-between gap-2">
            <p className="text-xs text-[var(--muted-foreground)]">
              Page {page + 1} of {Math.max(totalPages, 1)}
            </p>
            <div className="flex items-center gap-2">
              <Button
                variant="outlined"
                size="small"
                onClick={() => onPageChange(Math.max(page - 1, 0))}
                disabled={page <= 0}
              >
                Previous
              </Button>
              <Button
                variant="outlined"
                size="small"
                onClick={() => onPageChange(page + 1)}
                disabled={page + 1 >= totalPages}
              >
                Next
              </Button>
            </div>
          </div>
        </>
      ) : null}
    </div>
  );
}
