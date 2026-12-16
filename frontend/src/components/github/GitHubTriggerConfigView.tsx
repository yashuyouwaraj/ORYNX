"use client";

import { useEffect, useState } from "react";
import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import DialogContent from "@mui/material/DialogContent";
import DialogActions from "@mui/material/DialogActions";
import TextField from "@mui/material/TextField";
import {
  CheckCircle,
  Info,
  Key,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
} from "lucide-react";
import { useDispatch, useSelector } from "react-redux";
import { API_BASE_URL } from "@/services/api";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { EmptyState, ErrorState, LoadingSkeleton } from "@/components/ui/StateViews";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { useNavigate } from "react-router-dom";

interface GitHubConnection {
  id: number;
  provider: string;
  externalAccountId: string;
  scopes: string;
  status: "active" | "revoked" | "expired";
}

interface GitHubRepository {
  id: number;
  fullName: string;
  name: string;
  private: boolean;
}

interface GitHubTriggerFormValues {
  workflowId: number;
  triggerKey: string;
  name: string;
  eventType: string;
  repositoryFullName?: string;
  signingSecret?: string;
  replayWindowSeconds?: number;
  /** Optional: for closed events, capture closure metadata */
  closureActor?: string;
  closureTimestamp?: string;
  /** Optional: for pull_request closed events, capture merge status */
  pullRequestMerged?: boolean;
  pullRequestMergedAt?: string;
  pullRequestMergedBy?: string;
}

interface GitHubTriggerState {
  connections: GitHubConnection[];
  repositories: GitHubRepository[];
  trigger: GitHubTriggerFormValues;
  triggerLoading: boolean;
  triggerError: string | null;
  loadingConnections: boolean;
  loadingRepositories: boolean;
}

export default function GitHubTriggerConfigView() {
  const [state, setState] = useState<GitHubTriggerState>({
    connections: [],
    repositories: [],
    trigger: {
      workflowId: 0,
      triggerKey: "",
      name: "",
      eventType: "issues.opened",
      repositoryFullName: undefined,
    },
    triggerLoading: false,
    triggerError: "",
    loadingConnections: false,
    loadingRepositories: false,
  });
  const navigate = useNavigate();

  // Fetch connections
  const fetchConnections = async () => {
    setState((s) => ({ ...s, loadingConnections: true }));
    try {
      const res = await fetch(`${API_BASE_URL}/api/v1/github/connections`, {
        credentials: "include",
      });
      if (!res.ok) throw new Error(`Failed to fetch connections: ${res.status}`);
      const data = await res.json();
      setState((s) => ({ ...s, connections: data.connections || [], loadingConnections: false }));
    } catch (err: any) {
      setState((s) => ({ ...s, triggerError: err.message, loadingConnections: false }));
    }
  };

  // Fetch repositories from connections (mock/stub since backend doesn't list repos yet)
  const fetchRepositories = async () => {
    setState((s) => ({ ...s, loadingRepositories: true }));
    // In a full implementation, this would call the backend to list repos
    // For now, populate from connection data or use a stub
    const repos: GitHubRepository[] = [
      { id: 1, fullName: "orynx/orynx", name: "orynx", private: false },
      { id: 2, fullName: "user/repo", name: "repo", private: true },
    ];
    setState((s) => ({ ...s, repositories: repos, loadingRepositories: false }));
  };

  // Create trigger
  const handleCreateTrigger = async () => {
    setState((s) => ({ ...s, triggerLoading: true, triggerError: "" }));
    try {
      const payload = {
        workflowId: state.trigger.workflowId,
        triggerKey: state.trigger.triggerKey,
        name: state.trigger.name,
        eventType: state.trigger.eventType,
        repositoryFullName: state.trigger.repositoryFullName,
        signingSecret: state.trigger.signingSecret,
        replayWindowSeconds: state.trigger.replayWindowSeconds,
      };
      const response = await fetch(`${API_BASE_URL}/api/v1/github/triggers`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        body: JSON.stringify(payload),
        credentials: "include",
      });
      if (!response.ok) {
        const text = await response.text();
        throw new Error(`Failed to create trigger: ${response.status} ${text}`);
      }
      const data = await response.json();
      // Navigate back or show success
      navigate("/organizations/github-triggers");
    } catch (err: any) {
      setState((s) => ({ ...s, triggerError: err.message, triggerLoading: false }));
    }
  };

  // Effect to fetch data on mount
  useEffect(() => {
    fetchConnections();
    fetchRepositories();
  }, []);

  const connections = state.connections.filter(
    (c) => c.status === "active"
  );
  const repositories = state.repositories;

  if (state.loadingConnections || state.loadingRepositories) {
    return <LoadingSkeleton rows={3} height={50} />;
  }

  if (state.triggerError) {
    return <ErrorState title={"Failed to load GitHub data"} message={state.triggerError} onRetry={fetchConnections} />;
  }

  if (state.connections.length === 0) {
    return (
      <EmptyState
        title="No GitHub Connections"
        description="Connect a GitHub App installation first, then configure a trigger."
      />
    );
  }

  return (
    <div className="space-y-6">
      <SectionHeader
        title="GitHub Trigger Configuration"
        subtitle="Configure a GitHub webhook trigger"
      />

      {/* Connections selector */}
      {connections.length > 0 ? (
        <div className="mb-4">
          <p className="text-[12px] text-[#6B7280] mb-2">
            Selected Connection:
          </p>
          <p className="text-[13px] font-medium text-[#F1F5FA]">
            {connections[0].provider} App (Installation: {connections[0].externalAccountId})
          </p>
        </div>
      ) : (
        <EmptyState
          title="No Active Connections"
          description="Connect a GitHub App installation to configure triggers."
        />
      )}
      <div className="rounded-lg border border-[#243656] bg-[#070E1B] p-6">
        <form
          onSubmit={e => {
            e.preventDefault();
            handleCreateTrigger();
          }}
        >
          {/* Workflow selector */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Target Workflow
            </label>
            <select
              value={state.trigger.workflowId === 0 ? "" : String(state.trigger.workflowId)}
              onChange={(e) =>
                setState((s) => ({ ...s, trigger: { ...s.trigger, workflowId: e.target.value === "" ? 0 : Number(e.target.value) } }))
              }
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              <option value="">Select a workflow</option>
              {/* Workflows would be populated from the backend; placeholder for now */}
              <option value={1}>Workflow: CI Check (example)</option>
              <option value={2}>Workflow: Build & Test (example)</option>
            </select>
          </div>

          {/* Trigger key */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Trigger Key (lowercase slug)
            </label>
            <input
              value={state.trigger.triggerKey}
              onChange={(e) =>
                setState((s) => ({ ...s, trigger: { ...s.trigger, triggerKey: e.target.value } }))
              }
              placeholder="github-issues-opened"
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            />
            <p className="mt-1 text-xs text-[#6B7280]">
              Lowercase slug used as the webhook trigger key. Must match the key stored in the backend.
            </p>
          </div>

          {/* Name */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Display Name
            </label>
            <input
              value={state.trigger.name}
              onChange={(e) =>
                setState((s) => ({ ...s, trigger: { ...s.trigger, name: e.target.value } }))
              }
              placeholder="GitHub Issues Opened"
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            />
          </div>

          {/* Event type */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Expected Event Type
            </label>
            <input
              value={state.trigger.eventType}
              onChange={(e) =>
                setState((s) => ({ ...s, trigger: { ...s.trigger, eventType: e.target.value } }))
              }
              placeholder="issues.opened"
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            />
            <p className="mt-1 text-xs text-[#6B7280]">
              Supported events: <code>issues.opened</code>, <code>issues.closed</code>,
              <code>pull_request.opened</code>, <code>pull_request.closed</code>.
            </p>
          </div>

          {/* Repository selector */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Repository
            </label>
            <select
              value={state.trigger.repositoryFullName || ""}
              onChange={(e) =>
                setState((s) => ({
                  ...s,
                  trigger: { ...s.trigger, repositoryFullName: e.target.value || undefined },
                }))
              }
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              <option value="">All repositories the App has access to</option>
              {repositories.map((repo) => (
                <option key={repo.id} value={repo.fullName}>
                  {repo.fullName}
                </option>
              ))}
            </select>
          </div>

          {/* Signing secret (auto-populated from connection) */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Webhook Signing Secret
            </label>
            <input
              value={state.trigger.signingSecret || ""}
              disabled
              className="h-8 w-full rounded-md border border-[#243656] bg-[#051018] px-2.5 font-mono text-xs text-[#9FB1FA] focus:border-[#F59E3F] focus:outline-none"
              placeholder="Auto-populated from connection (decrypted at ingestion time)"
            />
            <p className="mt-1 text-xs text-[#6B7280]">
              Signing secret is decrypted via SecretCipher at webhook ingestion time. Never stored as plaintext.
            </p>
          </div>

          {/* Replay window (optional) */}
          <div className="mb-4">
            <label className="block text-[11px] text-zinc-400 mb-1">
              Replay Window (seconds)
            </label>
            <input
              value={state.trigger.replayWindowSeconds || ""}
              onChange={(e) =>
                setState((s) => ({
                  ...s,
                  trigger: { ...s.trigger, replayWindowSeconds: e.target ? Number(e.target.value) : undefined },
                }))
              }
              placeholder="30"
              type="number"
              className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            />
            <p className="mt-1 text-xs text-[#6B7280]">
              Optional replay window for the poller. Default: 30 seconds.
            </p>
          </div>

          {/* Submit button */}
          <div>
            <Button
              type="submit"
              disabled={state.triggerLoading}
              variant="contained"
              sx={{ mt: 2, width: "100%" }}
            >
              {state.triggerLoading ? "Creating..." : "Create Trigger"}
            </Button>
          </div>
        </form>
      </div>
    </div>
  );
}