"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import { Link2, Unlink, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useMemo, useState } from "react";

import { getWorkflows } from "@/services/api";
import type { Workflow } from "@/types/workflow";

export interface ChainConfigurationPanelProps {
  open: boolean;
  onClose: () => void;
  currentWorkflowId: number | null;
  dependsOnWorkflowId: number | null;
  autoTriggerOnDependency: boolean;
  onChange: (patch: { dependsOnWorkflowId?: number | null; autoTriggerOnDependency?: boolean }) => void;
}

export default function ChainConfigurationPanel({
  open,
  onClose,
  currentWorkflowId,
  dependsOnWorkflowId,
  autoTriggerOnDependency,
  onChange,
}: ChainConfigurationPanelProps) {
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const loadWorkflows = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const token = typeof window !== "undefined" ? (localStorage.getItem("accessToken") || localStorage.getItem("token")) : null;
      if (!token) {
        setError("Authentication required");
        setWorkflows([]);
        return;
      }
      const data = await getWorkflows(token, 200);
      setWorkflows(Array.isArray(data) ? data : []);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load workflows");
      setWorkflows([]);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void loadWorkflows();
  }, [open, loadWorkflows]);

  const selectable = useMemo(
    () => workflows.filter((w) => w.id !== currentWorkflowId),
    [workflows, currentWorkflowId],
  );

  const selected = useMemo(
    () => selectable.find((w) => w.id === dependsOnWorkflowId) || null,
    [selectable, dependsOnWorkflowId],
  );

  return (
    <Dialog
      open={open}
      onClose={onClose}
      fullWidth
      maxWidth="sm"
      slotProps={{ paper: { sx: { borderRadius: 2 } } }}
    >
      <div className="p-5">
        <div className="flex items-center justify-between gap-3 mb-4">
          <div>
            <h3 className="text-lg font-semibold text-[var(--foreground)]">Workflow chain</h3>
            <p className="text-sm text-[var(--muted-foreground)] mt-1">
              Optionally run this workflow after another workflow completes successfully.
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="text-[var(--muted-foreground)] hover:text-[var(--foreground)] text-sm"
          >
            Close
          </button>
        </div>

        {error && (
          <div className="mb-3 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">
            {error}
          </div>
        )}

        <div className="space-y-4">
          <div>
            <label className="block text-sm font-medium text-[var(--foreground)] mb-1">
              Depends on (parent workflow)
            </label>
            <select
              className="w-full rounded-md border border-[var(--border)] bg-[var(--background)] px-3 py-2 text-sm"
              value={dependsOnWorkflowId ?? ""}
              onChange={(e) => {
                const v = e.target.value;
                if (!v) {
                  onChange({ dependsOnWorkflowId: null, autoTriggerOnDependency: false });
                  return;
                }
                const id = Number(v);
                if (!Number.isFinite(id)) return;
                onChange({ dependsOnWorkflowId: id });
              }}
              disabled={loading}
            >
              <option value="">No dependency</option>
              {selectable.map((w) => (
                <option key={w.id} value={w.id}>
                  #{w.id} — {w.name || "Untitled"}
                </option>
              ))}
            </select>
            <p className="text-xs text-[var(--muted-foreground)] mt-1">
              Selecting a dependency means this workflow will only run after the parent completes successfully (per backend rules). Input mapping from parent to child is not supported by the current backend contract; child runs use their normal input/start behavior.
            </p>
          </div>

          <div className="flex items-center gap-2">
            <input
              id="autoTriggerOnDependency"
              type="checkbox"
              checked={autoTriggerOnDependency}
              onChange={(e) => onChange({ autoTriggerOnDependency: e.target.checked })}
              disabled={!dependsOnWorkflowId}
              className="h-4 w-4"
            />
            <label htmlFor="autoTriggerOnDependency" className="text-sm text-[var(--foreground)]">
              Auto-trigger this workflow when the parent completes successfully
            </label>
          </div>
          {!dependsOnWorkflowId && (
            <p className="text-xs text-[var(--muted-foreground)]">Set a dependency first to enable auto-trigger.</p>
          )}

          {selected && (
            <div className="rounded-md border border-[var(--border)] bg-[var(--muted)]/30 px-3 py-2 text-xs text-[var(--muted-foreground)]">
              <div className="flex items-center gap-2">
                <Link2 className="h-4 w-4" />
                <span>Chained from: <span className="font-medium text-[var(--foreground)]">#{selected.id} {selected.name || "Untitled"}</span></span>
              </div>
              <div className="mt-1">Version resolution follows current backend behavior (latest applicable version at chain time).</div>
            </div>
          )}

          <div className="flex items-center justify-between pt-2">
            <Button
              variant="outlined"
              size="small"
              startIcon={<RefreshCw className="h-4 w-4" />}
              onClick={() => void loadWorkflows()}
              disabled={loading}
            >
              Refresh list
            </Button>
            {dependsOnWorkflowId && (
              <Button
                variant="outlined"
                size="small"
                color="error"
                startIcon={<Unlink className="h-4 w-4" />}
                onClick={() => onChange({ dependsOnWorkflowId: null, autoTriggerOnDependency: false })}
              >
                Remove dependency
              </Button>
            )}
          </div>
        </div>
      </div>
    </Dialog>
  );
}
