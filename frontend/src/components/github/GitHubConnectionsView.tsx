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
  userId: number;
  provider: string;
  externalAccountId: string;
  status: "active" | "revoked" | "expired";
  createdAt: number;
  updatedAt: number;
  scopes?: string;
}

interface GitHubConnectionFormValues {
  installationId: string;
  scopes: string;
}

export default function GitHubConnectionsView() {
  const [connections, setConnections] = useState<GitHubConnection[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [showDisconnectDialog, setShowDisconnectDialog] = useState(false);
  const [connectionToDisconnect, setConnectionToDisconnect] = useState<GitHubConnection | null>(null);
  const navigate = useNavigate();

  const fetchConnections = async () => {
    setLoading(true);
    setError(null);
    try {
      const response = await fetch(
        `${API_BASE_URL}/api/v1/github/connections`,
        {
          credentials: "include",
        }
      );
      if (!response.ok) {
        const text = await response.text();
        throw new Error(`Failed to fetch connections: ${response.status} ${text}`);
      }
      const data = await response.json();
      setConnections(data.connections || []);
    } catch (err: any) {
      setError(err.message || "Failed to fetch connections");
    } finally {
      setLoading(false);
    }
  };

  const handleDisconnect = async (connectionId: number) => {
    setShowDisconnectDialog(true);
    setConnectionToDisconnect(
      connections.find((c) => c.id === connectionId) || null
    );
  };

  const confirmDisconnect = async () => {
    const conn = connectionToDisconnect;
    if (!conn) return;
    setShowDisconnectDialog(false);
    setLoading(true);
    setError(null);
    try {
      const response = await fetch(
        `${API_BASE_URL}/api/v1/github/connections/${conn.id}/disconnect`,
        {
          method: "POST",
          credentials: "include",
        }
      );
      if (!response.ok) {
        const text = await response.text();
        throw new Error(`Failed to disconnect: ${response.status} ${text}`);
      }
      await fetchConnections();
    } catch (err: any) {
      setError(err.message || "Failed to disconnect");
    } finally {
      setLoading(false);
    }
  };

  // Effect to fetch connections on mount
  useEffect(() => {
    fetchConnections();
  }, []);

  if (loading) {
    return <LoadingSkeleton rows={2} height={50} />;
  }

  if (error) {
    return <ErrorState title={"Failed to load GitHub connections"} message={error} onRetry={fetchConnections} />;
  }

  if (connections.length === 0) {
    return (
      <EmptyState
        title="No GitHub Connections"
        description="Connect your GitHub App installation to enable webhook processing and trigger configuration."
        action={
          <Button
            variant="contained"
            onClick={() => navigate("/organizations/github-connections/add")}
            sx={{ mt: 2 }}
          >
            Add GitHub Connection
          </Button>
        }
      />
    );
  }

  return (
    <div className="space-y-4">
      <SectionHeader title="GitHub Connections" subtitle="Your installed GitHub App connections" />

      {connections.map((conn) => (
        <div
          key={conn.id}
          className={
            "rounded-lg border border-[#243656] bg-[#070E1B] p-4 hover:bg-[#081424] transition-colors"
          }
        >
          <div className="flex items-start gap-3">
            <div className="flex-shrink-0 h-10 w-10 rounded-md border border-[#243656] bg-[#12203A] flex items-center justify-center">
              <Key className="h-5 w-5 text-[#9FB1CA]" aria-hidden="true" />
            </div>
            <div className="flex-1 min-w-0">
              <p className="text-[13px] font-medium text-[#F1F5FA]">{conn.provider} App (Installation: {conn.externalAccountId})</p>
              <p className="mt-0.5 text-xs text-[#9FB1CA]">
                Status: <StatusBadge status={conn.status} />
              </p>
              <p className="mt-0.5 text-xs text-[#6B7280]">
                Created: {new Date(conn.createdAt).toLocaleDateString()}
              </p>
            </div>
          </div>
          {conn.status === "active" && (
            <div className="mt-3 pt-2 border-t border-[#243656]">
              <Button
                variant="outlined"
                size="small"
                onClick={() => handleDisconnect(conn.id)}
                sx={{ mr: 1 }}
              >
                Disconnect
              </Button>
              <Button
                variant="text"
                size="small"
                onClick={() => setShowDisconnectDialog(true)}
              >
                Remove
              </Button>
            </div>
          )}
          {conn.status !== "active" && (
            <p className="mt-1 text-xs text-[#EF4444]">
              {conn.status === "revoked" ? "Connection revoked" : "Connection expired"}
            </p>
          )}
        </div>
      ))}

      {connections.length > 0 && (
        <EmptyState
          title="No Active Triggers"
          description="Configure an `issues.opened` trigger to start receiving webhook events."
          action={
            <Button
              variant="outlined"
              size="small"
              onClick={() => navigate("/organizations/github-triggers/create")}
              sx={{ mt: 2 }}
            >
              Create Trigger
            </Button>
          }
        />
      )}
    </div>
  );
}