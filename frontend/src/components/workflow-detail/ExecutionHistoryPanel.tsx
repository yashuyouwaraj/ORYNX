"use client";

import Button from "@mui/material/Button";
import Table from "@mui/material/Table";
import TableBody from "@mui/material/TableBody";
import TableCell from "@mui/material/TableCell";
import TableHead from "@mui/material/TableHead";
import TableRow from "@mui/material/TableRow";
import { RefreshCw } from "lucide-react";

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
        count={totalElements}
        subtitle="Paginated workflow execution runs from orchestrator-service"
        actions={
          <Button
            variant="outlined"
            size="small"
            onClick={onRefresh}
            disabled={loading}
            startIcon={<RefreshCw className="h-3.5 w-3.5" />}
          >
            Refresh
          </Button>
        }
      />

      {error && (
        <ErrorState
          compact
          title="Unable to load execution history"
          message={error}
          onRetry={onRefresh}
        />
      )}

      {loading && executions.length === 0 ? (
        <LoadingSkeleton rows={4} height={40} />
      ) : executions.length === 0 ? (
        <EmptyState
          compact
          title="No executions recorded"
          description="Start this workflow to create an execution run."
        />
      ) : (
        <div className="space-y-2.5">
          <div className="overflow-x-auto rounded-lg border border-[#243656] bg-[#0C1628]">
            <Table size="small" aria-label="Workflow execution history">
              <TableHead>
                <TableRow>
                  <TableCell>Execution</TableCell>
                  <TableCell>Version</TableCell>
                  <TableCell>Status</TableCell>
                  <TableCell>Started</TableCell>
                  <TableCell>Completed</TableCell>
                  <TableCell align="right">Duration</TableCell>
                </TableRow>
              </TableHead>
              <TableBody>
                {executions.map((exec) => {
                  const selected = exec.id === selectedExecutionId;
                  return (
                    <TableRow
                      key={exec.id}
                      selected={selected}
                      onClick={() =>
                        onSelectExecution(selected ? null : exec.id)
                      }
                      sx={{ cursor: "pointer" }}
                    >
                      <TableCell>
                        <span className="font-mono text-xs text-cyan-300">
                          #{exec.id}
                        </span>
                      </TableCell>
                      <TableCell>
                        <span className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[11px] text-zinc-200">
                          v{exec.versionNumber ?? 1}
                        </span>
                      </TableCell>
                      <TableCell>
                        <StatusBadge status={exec.status} />
                      </TableCell>
                      <TableCell>
                        <span className="font-mono text-[11px] text-zinc-400">
                          {formatEpochTimestamp(exec.startedAt)}
                        </span>
                      </TableCell>
                      <TableCell>
                        <span className="font-mono text-[11px] text-zinc-400">
                          {formatEpochTimestamp(exec.completedAt)}
                        </span>
                      </TableCell>
                      <TableCell align="right">
                        <span className="font-mono text-xs tabular-nums text-zinc-200">
                          {exec.status === "RUNNING" &&
                          exec.startedAt &&
                          !exec.completedAt
                            ? "In progress"
                            : formatDurationMs(exec.startedAt, exec.completedAt)}
                        </span>
                      </TableCell>
                    </TableRow>
                  );
                })}
              </TableBody>
            </Table>
          </div>

          <div className="flex items-center justify-between text-xs text-zinc-400">
            <span className="font-mono text-[11px]">
              Page {page + 1} of {Math.max(1, totalPages)}
            </span>
            <div className="flex items-center gap-2">
              <Button
                variant="outlined"
                size="small"
                disabled={page <= 0 || loading}
                onClick={() => onPageChange(page - 1)}
              >
                Previous
              </Button>
              <Button
                variant="outlined"
                size="small"
                disabled={page + 1 >= totalPages || loading}
                onClick={() => onPageChange(page + 1)}
              >
                Next
              </Button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
