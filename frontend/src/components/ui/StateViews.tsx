"use client";

import Button from "@mui/material/Button";
import Skeleton from "@mui/material/Skeleton";
import type { ReactNode } from "react";
import { AlertCircle, Inbox, RefreshCw } from "lucide-react";

export interface EmptyStateProps {
  title: string;
  description: string;
  icon?: ReactNode;
  action?: ReactNode;
  compact?: boolean;
}

export function EmptyState({
  title,
  description,
  icon,
  action,
  compact = false,
}: EmptyStateProps) {
  return (
    <div
      role="status"
      className={`flex flex-col items-center justify-center rounded-lg border border-white/[0.06] bg-[#0F1116] text-center ${
        compact ? "px-4 py-8" : "px-6 py-12"
      }`}
    >
      <div className="mb-2.5 flex h-8 w-8 items-center justify-center rounded-md border border-white/[0.08] bg-[#161922] text-zinc-400">
        {icon ?? <Inbox className="h-4 w-4" aria-hidden="true" />}
      </div>
      <p className="text-[13px] font-medium text-[#EDEDEF]">{title}</p>
      <p className="mt-1 max-w-sm text-xs leading-5 text-zinc-500">
        {description}
      </p>
      {action && <div className="mt-4">{action}</div>}
    </div>
  );
}

export interface ErrorStateProps {
  title?: string;
  message: string;
  onRetry?: () => void;
  compact?: boolean;
}

export function ErrorState({
  title = "Unable to load data",
  message,
  onRetry,
  compact = false,
}: ErrorStateProps) {
  return (
    <div
      role="alert"
      className={`flex flex-col justify-between gap-3 rounded-lg border border-rose-500/25 bg-rose-500/[0.06] sm:flex-row sm:items-center ${
        compact ? "px-3.5 py-2.5" : "px-4 py-3.5"
      }`}
    >
      <div className="flex items-start gap-2.5">
        <AlertCircle
          aria-hidden="true"
          className="mt-0.5 h-4 w-4 shrink-0 text-rose-400"
        />
        <div className="min-w-0">
          <p className="text-[13px] font-medium text-rose-200">{title}</p>
          <p className="mt-0.5 break-words text-xs text-rose-300/80">
            {message}
          </p>
        </div>
      </div>

      {onRetry && (
        <Button
          variant="outlined"
          size="small"
          onClick={onRetry}
          startIcon={<RefreshCw className="h-3.5 w-3.5" />}
          sx={{
            shrink: 0,
            borderColor: "rgba(244, 63, 94, 0.35)",
            color: "#FDA4AF",
            "&:hover": {
              borderColor: "rgba(244, 63, 94, 0.55)",
              backgroundColor: "rgba(244, 63, 94, 0.12)",
            },
          }}
        >
          Retry
        </Button>
      )}
    </div>
  );
}

export function LoadingSkeleton({
  rows = 3,
  height = 44,
}: {
  rows?: number;
  height?: number;
}) {
  return (
    <div
      role="status"
      aria-label="Loading content"
      className="space-y-2 rounded-lg border border-white/[0.06] bg-[#0F1116] p-3"
    >
      {Array.from({ length: rows }).map((_, i) => (
        <Skeleton
          key={i}
          variant="rounded"
          height={height}
          sx={{ borderRadius: "6px" }}
        />
      ))}
    </div>
  );
}
