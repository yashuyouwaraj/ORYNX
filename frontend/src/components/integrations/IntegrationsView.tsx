"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import DialogActions from "@mui/material/DialogActions";
import DialogContent from "@mui/material/DialogContent";
import DialogTitle from "@mui/material/DialogTitle";
import Drawer from "@mui/material/Drawer";
import Tab from "@mui/material/Tab";
import Tabs from "@mui/material/Tabs";
import {
  AlertTriangle,
  ArrowUpRight,
  CheckCircle2,
  Copy,
  Database,
  FileSpreadsheet,
  FolderOpen,
  GitBranch,
  History,
  KeyRound,
  Mail,
  MessageSquare,
  Play,
  Plug,
  Plus,
  RefreshCw,
  RotateCw,
  ShieldCheck,
  Trash2,
  Webhook,
  X,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { EmptyState, ErrorState, LoadingSkeleton } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { GlassIcons, SpotlightCard } from "@/components/reactbits";
import {
  API_BASE_URL,
  createConnectorConnection,
  createConnectorSubscription,
  deleteConnectorConnection,
  deleteConnectorSubscription,
  disableConnectorSubscription,
  enableConnectorSubscription,
  getConnectorConnections,
  getConnectorOAuthAuthorizeUrl,
  getConnectorProviders,
  getConnectorSubscriptionDeliveries,
  getConnectorSubscriptions,
  getGoogleOAuthStatus,
  getTenantSecrets,
  getWorkflowsPage,
  rotateConnectorSubscriptionSecret,
  testConnectorSubscription,
  updateConnectorSubscription,
  type GoogleOAuthStatus,
} from "@/services/api";
import type {
  ConnectorAuthType,
  ConnectorConnection,
  ConnectorDelivery,
  ConnectorProviderDescriptor,
  ConnectorProviderType,
  ConnectorSubscription,
  ConnectorTestEventResult,
} from "@/types/connector";
import type { SecretMetadata } from "@/types/organization";
import type { Workflow } from "@/types/workflow";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

function providerIcon(provider: string) {
  switch (provider) {
    case "GITHUB":
      return <GitBranch className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />;
    case "GMAIL":
      return <Mail className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />;
    case "GOOGLE_SHEETS":
      return <FileSpreadsheet className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />;
    case "GOOGLE_DRIVE":
      return <FolderOpen className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />;
    case "SLACK":
      return <MessageSquare className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />;
    default:
      return <Database className="h-4 w-4 text-[#9FB1CA]" aria-hidden="true" />;
  }
}

function isGoogleOAuthProvider(provider: string): provider is "GMAIL" | "GOOGLE_SHEETS" | "GOOGLE_DRIVE" {
  return provider === "GMAIL" || provider === "GOOGLE_SHEETS" || provider === "GOOGLE_DRIVE";
}

function deliveryStatusClass(status: string): string {
  switch (status) {
    case "DISPATCHED":
      return "border-emerald-500/40 bg-emerald-500/15 text-emerald-300";
    case "FAILED":
      return "border-rose-500/40 bg-rose-500/15 text-rose-300";
    case "CLAIMED":
      return "border-[#F59E3F]/50 bg-[#F59E3F]/15 text-[#F7B267]";
    default:
      return "border-[#344D78] bg-[#12203A] text-[#9FB1CA]";
  }
}

export default function IntegrationsView() {
  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener("focus", onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener("focus", onStoreChange);
      };
    },
    readAuthToken,
    () => undefined,
  );

  const [tabIndex, setTabIndex] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [banner, setBanner] = useState<{ type: "success" | "error"; text: string } | null>(() => {
    if (typeof window === "undefined") return null;
    const params = new URLSearchParams(window.location.search);
    const connected = params.get("connected");
    const oauthError = params.get("oauthError");
    if (connected) {
      return { type: "success", text: `Connected ${connected} account via OAuth.` };
    }
    if (oauthError) {
      return { type: "error", text: `OAuth authorization failed: ${oauthError}` };
    }
    return null;
  });

  const [providers, setProviders] = useState<ConnectorProviderDescriptor[]>([]);
  const [connections, setConnections] = useState<ConnectorConnection[]>([]);
  const [subscriptions, setSubscriptions] = useState<ConnectorSubscription[]>([]);
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [secrets, setSecrets] = useState<SecretMetadata[]>([]);
  const [googleOAuthStatus, setGoogleOAuthStatus] = useState<GoogleOAuthStatus | null>(null);

  // One-time secret banner (cleared on dismiss, never persisted)
  const [oneTimeSecret, setOneTimeSecret] = useState<{
    subscriptionKey: string;
    secret: string;
    ingressPath?: string | null;
  } | null>(null);

  // Connect modal state (GitHub / Slack manual app credentials)
  const [connectProvider, setConnectProvider] = useState<ConnectorProviderType | null>(null);
  const [connDisplayName, setConnDisplayName] = useState("");
  const [connExternalId, setConnExternalId] = useState("");
  const [connSigningSecret, setConnSigningSecret] = useState("");
  const [connSubmitting, setConnSubmitting] = useState(false);

  // Disconnect confirmation
  const [disconnectTarget, setDisconnectTarget] = useState<ConnectorConnection | null>(null);

  // Subscription Create / Edit modal state
  const [subModalOpen, setSubModalOpen] = useState(false);
  const [editingSub, setEditingSub] = useState<ConnectorSubscription | null>(null);
  const [subConnectionId, setSubConnectionId] = useState<number>(0);
  const [subWorkflowId, setSubWorkflowId] = useState<number>(0);
  const [subEventType, setSubEventType] = useState("");
  const [subPollInterval, setSubPollInterval] = useState(60);
  const [subConfig, setSubConfig] = useState<Record<string, string>>({});
  const [subSubmitting, setSubSubmitting] = useState(false);

  // Delete / Rotate confirmation
  const [deleteSubTarget, setDeleteSubTarget] = useState<ConnectorSubscription | null>(null);
  const [rotateTarget, setRotateTarget] = useState<ConnectorSubscription | null>(null);

  // Test event preview
  const [testResult, setTestResult] = useState<ConnectorTestEventResult | null>(null);
  const [testSubTarget, setTestSubTarget] = useState<ConnectorSubscription | null>(null);

  // Delivery history drawer
  const [historySub, setHistorySub] = useState<ConnectorSubscription | null>(null);
  const [deliveries, setDeliveries] = useState<ConnectorDelivery[]>([]);
  const [deliveriesLoading, setDeliveriesLoading] = useState(false);
  const [deliveriesPage, setDeliveriesPage] = useState(0);
  const [deliveriesTotalPages, setDeliveriesTotalPages] = useState(0);

  const loadAll = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [provList, connList, subList, wfPage, secList, oauthStat] = await Promise.all([
        getConnectorProviders(authToken),
        getConnectorConnections(authToken),
        getConnectorSubscriptions(authToken),
        getWorkflowsPage(authToken, 0, 100).catch(() => ({ content: [] as Workflow[] })),
        getTenantSecrets(authToken).catch(() => [] as SecretMetadata[]),
        getGoogleOAuthStatus(authToken).catch(() => null),
      ]);
      setProviders(provList);
      setConnections(connList);
      setSubscriptions(subList);
      setWorkflows(wfPage.content ?? []);
      setSecrets(secList);
      setGoogleOAuthStatus(oauthStat);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : "Failed to load connectors");
    } finally {
      setLoading(false);
    }
  }, [authToken]);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const [provList, connList, subList, wfPage, secList, oauthStat] = await Promise.all([
          getConnectorProviders(authToken),
          getConnectorConnections(authToken),
          getConnectorSubscriptions(authToken),
          getWorkflowsPage(authToken, 0, 100).catch(() => ({ content: [] as Workflow[] })),
          getTenantSecrets(authToken).catch(() => [] as SecretMetadata[]),
          getGoogleOAuthStatus(authToken).catch(() => null),
        ]);
        if (cancelled) return;
        setProviders(provList);
        setConnections(connList);
        setSubscriptions(subList);
        setWorkflows(wfPage.content ?? []);
        setSecrets(secList);
        setGoogleOAuthStatus(oauthStat);
        setError(null);
      } catch (err: unknown) {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : "Failed to load connectors");
        }
      } finally {
        if (!cancelled) {
          setLoading(false);
        }
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [authToken]);

  const providerMap = useMemo(() => {
    const map = new Map<string, ConnectorProviderDescriptor>();
    for (const p of providers) map.set(p.provider, p);
    return map;
  }, [providers]);

  const connectionMap = useMemo(() => {
    const map = new Map<number, ConnectorConnection>();
    for (const c of connections) map.set(c.id, c);
    return map;
  }, [connections]);

  const workflowMap = useMemo(() => {
    const map = new Map<number, Workflow>();
    for (const w of workflows) map.set(w.id, w);
    return map;
  }, [workflows]);

  const handleStartConnect = async (provider: string) => {
    setBanner(null);
    if (isGoogleOAuthProvider(provider)) {
      try {
        const res = await getConnectorOAuthAuthorizeUrl(provider, authToken);
        window.location.assign(res.authorizationUrl);
      } catch (err: unknown) {
        setBanner({
          type: "error",
          text: err instanceof Error ? err.message : "Failed to start Google OAuth flow",
        });
      }
      return;
    }
    if (provider === "GITHUB" || provider === "SLACK") {
      setConnectProvider(provider);
      setConnDisplayName("");
      setConnExternalId("");
      setConnSigningSecret("");
    }
  };

  const handleCreateManualConnection = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!connectProvider) return;
    setConnSubmitting(true);
    setBanner(null);
    try {
      const authType: ConnectorAuthType =
        connectProvider === "GITHUB" ? "GITHUB_APP" : "SIGNING_SECRET";
      await createConnectorConnection(
        {
          provider: connectProvider,
          displayName: connDisplayName.trim(),
          externalAccountId: connExternalId.trim(),
          authType,
          scopes: connectProvider === "GITHUB"
            ? ["issues:read", "pull_requests:read", "contents:read", "actions:read"]
            : ["app_mentions:read", "channels:history", "commands"],
          credentials:
            connectProvider === "GITHUB"
              ? { installationId: connExternalId.trim(), signingSecret: connSigningSecret.trim() }
              : { teamId: connExternalId.trim(), signingSecret: connSigningSecret.trim() },
        },
        authToken,
      );
      setConnectProvider(null);
      setBanner({ type: "success", text: `${connectProvider} connection created.` });
      await loadAll();
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to create connection",
      });
    } finally {
      setConnSubmitting(false);
    }
  };

  const handleConfirmDisconnect = async () => {
    if (!disconnectTarget) return;
    try {
      await deleteConnectorConnection(disconnectTarget.id, authToken);
      setDisconnectTarget(null);
      setBanner({ type: "success", text: "Connection disconnected and subscriptions removed." });
      await loadAll();
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to disconnect",
      });
    }
  };

  const openCreateSubscription = (preselectedConnectionId?: number) => {
    const firstConn =
      connections.find((c) => c.id === preselectedConnectionId) ?? connections[0];
    if (!firstConn) {
      setBanner({ type: "error", text: "Connect an app first before creating a trigger subscription." });
      return;
    }
    const desc = providerMap.get(firstConn.provider);
    setEditingSub(null);
    setSubConnectionId(firstConn.id);
    setSubWorkflowId(workflows[0]?.id ?? 0);
    setSubEventType(desc?.supportedEvents[0] ?? "");
    setSubPollInterval(60);
    setSubConfig({});
    setSubModalOpen(true);
  };

  const openEditSubscription = (sub: ConnectorSubscription) => {
    setEditingSub(sub);
    setSubConnectionId(sub.connectionId);
    setSubWorkflowId(sub.workflowId);
    setSubEventType(sub.eventType);
    setSubPollInterval(sub.pollIntervalSeconds || 60);
    const cfg: Record<string, string> = {};
    for (const [k, v] of Object.entries(sub.config ?? {})) {
      cfg[k] = v != null ? String(v) : "";
    }
    setSubConfig(cfg);
    setSubModalOpen(true);
  };

  const handleSaveSubscription = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!subWorkflowId) {
      setBanner({ type: "error", text: "Select a target workflow." });
      return;
    }
    setSubSubmitting(true);
    setBanner(null);
    try {
      const cleanedConfig: Record<string, unknown> = {};
      for (const [k, v] of Object.entries(subConfig)) {
        if (v.trim() !== "") cleanedConfig[k] = v.trim();
      }
      if (editingSub) {
        await updateConnectorSubscription(
          editingSub.id,
          {
            workflowId: subWorkflowId,
            eventType: subEventType,
            config: cleanedConfig,
            pollIntervalSeconds: subPollInterval,
          },
          authToken,
        );
        setBanner({ type: "success", text: "Subscription updated." });
      } else {
        const created = await createConnectorSubscription(
          {
            connectionId: subConnectionId,
            workflowId: subWorkflowId,
            eventType: subEventType,
            config: cleanedConfig,
            pollIntervalSeconds: subPollInterval,
          },
          authToken,
        );
        if (created.signingSecret) {
          setOneTimeSecret({
            subscriptionKey: created.subscriptionKey,
            secret: created.signingSecret,
            ingressPath: created.ingressPath,
          });
        }
        setBanner({ type: "success", text: "Connector trigger subscription created." });
      }
      setSubModalOpen(false);
      await loadAll();
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to save subscription",
      });
    } finally {
      setSubSubmitting(false);
    }
  };

  const handleToggleSubscription = async (sub: ConnectorSubscription) => {
    try {
      if (sub.enabled) {
        await disableConnectorSubscription(sub.id, authToken);
      } else {
        await enableConnectorSubscription(sub.id, authToken);
      }
      await loadAll();
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to update subscription status",
      });
    }
  };

  const handleConfirmRotate = async () => {
    if (!rotateTarget) return;
    try {
      const updated = await rotateConnectorSubscriptionSecret(rotateTarget.id, authToken);
      setRotateTarget(null);
      if (updated.signingSecret) {
        setOneTimeSecret({
          subscriptionKey: updated.subscriptionKey,
          secret: updated.signingSecret,
          ingressPath: updated.ingressPath,
        });
      }
      setBanner({ type: "success", text: "Signing secret rotated. Previous secret is now invalid." });
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to rotate secret",
      });
    }
  };

  const handleConfirmDeleteSub = async () => {
    if (!deleteSubTarget) return;
    try {
      await deleteConnectorSubscription(deleteSubTarget.id, authToken);
      setDeleteSubTarget(null);
      setBanner({ type: "success", text: "Subscription deleted." });
      await loadAll();
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to delete subscription",
      });
    }
  };

  const handleRunTestEvent = async (sub: ConnectorSubscription) => {
    setTestSubTarget(sub);
    setTestResult(null);
    try {
      const res = await testConnectorSubscription(sub.id, undefined, authToken);
      setTestResult(res);
    } catch (err: unknown) {
      setBanner({
        type: "error",
        text: err instanceof Error ? err.message : "Failed to run test event",
      });
      setTestSubTarget(null);
    }
  };

  const loadDeliveries = useCallback(
    async (sub: ConnectorSubscription, page = 0) => {
      setHistorySub(sub);
      setDeliveriesLoading(true);
      setDeliveriesPage(page);
      try {
        const res = await getConnectorSubscriptionDeliveries(sub.id, page, 20, authToken);
        setDeliveries(res.content ?? []);
        setDeliveriesTotalPages(res.totalPages ?? 1);
      } catch (err: unknown) {
        setBanner({
          type: "error",
          text: err instanceof Error ? err.message : "Failed to load delivery history",
        });
      } finally {
        setDeliveriesLoading(false);
      }
    },
    [authToken],
  );

  const activeSubConnection = connectionMap.get(subConnectionId);
  const activeSubProvider = editingSub?.provider ?? activeSubConnection?.provider;
  const activeSubDescriptor = activeSubProvider ? providerMap.get(activeSubProvider) : undefined;

  if (loading) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Native App Connectors"
          subtitle="Connect external apps, manage OAuth & webhook secrets, and inspect durable trigger deliveries."
        />
        <LoadingSkeleton rows={4} height={72} />
      </div>
    );
  }

  if (error) {
    return (
      <ErrorState
        title="Failed to load Connectors Hub"
        message={error}
        onRetry={loadAll}
      />
    );
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Native App Connectors"
        subtitle="Connect GitHub, Gmail, Google Sheets, Google Drive, and Slack to trigger ORYNX workflows durably."
        actions={
          <div className="flex items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              startIcon={<RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />}
              onClick={loadAll}
            >
              Refresh
            </Button>
            <Button
              variant="contained"
              size="small"
              startIcon={<Plus className="h-3.5 w-3.5" aria-hidden="true" />}
              onClick={() => openCreateSubscription()}
              disabled={connections.length === 0}
            >
              New Trigger
            </Button>
          </div>
        }
      />

      {googleOAuthStatus && !googleOAuthStatus.configured && (
        <SpotlightCard className="border-amber-500/35 bg-[#0C1628] p-4">
          <div className="flex items-start gap-3">
            <GlassIcons icon={<KeyRound className="h-4 w-4" aria-hidden="true" />} tone="amber" size="sm" />
            <div className="space-y-1 text-xs">
              <p className="font-semibold text-[#F7B267]">
                Google OAuth Needs Administrator Configuration (Gmail, Sheets, Drive)
              </p>
              <p className="text-[#9FB1CA]">
                Google OAuth cannot start until an administrator configures{" "}
                <span className="font-mono text-amber-200">
                  {googleOAuthStatus.missingVariables.join(", ")}
                </span>{" "}
                in the server environment for <code className="font-mono text-[#F1F5FA]">orchestrator-service</code>.
                Registered callback URI:{" "}
                <code className="font-mono text-[#9FB1CA]">{googleOAuthStatus.redirectUri}</code>
              </p>
            </div>
          </div>
        </SpotlightCard>
      )}

      {banner && (
        <div
          role="status"
          className={`flex items-center justify-between rounded-lg border px-4 py-3 text-xs ${
            banner.type === "success"
              ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-200"
              : "border-rose-500/40 bg-rose-500/10 text-rose-200"
          }`}
        >
          <span className="flex items-center gap-2">
            {banner.type === "success" ? (
              <CheckCircle2 className="h-4 w-4 shrink-0" aria-hidden="true" />
            ) : (
              <AlertTriangle className="h-4 w-4 shrink-0" aria-hidden="true" />
            )}
            {banner.text}
          </span>
          <button
            type="button"
            aria-label="Dismiss message"
            onClick={() => setBanner(null)}
            className="text-current opacity-70 hover:opacity-100"
          >
            <X className="h-4 w-4" aria-hidden="true" />
          </button>
        </div>
      )}

      {oneTimeSecret && (
        <div
          role="alert"
          className="rounded-lg border border-[#F59E3F]/60 bg-[#F59E3F]/10 p-4 text-xs text-[#F1F5FA]"
        >
          <div className="flex items-start justify-between gap-4">
            <div className="space-y-2">
              <p className="font-semibold text-[#F7B267]">
                One-Time Webhook Signing Secret (Copy now — never shown again)
              </p>
              <div className="flex flex-wrap items-center gap-2">
                <code className="rounded bg-[#070E1B] px-2.5 py-1 font-mono text-[11px] text-[#F7B267]">
                  {oneTimeSecret.secret}
                </code>
                <Button
                  size="small"
                  variant="outlined"
                  startIcon={<Copy className="h-3 w-3" aria-hidden="true" />}
                  onClick={() => navigator.clipboard?.writeText(oneTimeSecret.secret)}
                >
                  Copy Secret
                </Button>
              </div>
              {oneTimeSecret.ingressPath && (
                <p className="text-[#9FB1CA]">
                  Ingress URL:{" "}
                  <code className="font-mono text-[#F1F5FA]">
                    {API_BASE_URL}
                    {oneTimeSecret.ingressPath}
                  </code>
                </p>
              )}
            </div>
            <Button size="small" variant="text" onClick={() => setOneTimeSecret(null)}>
              Dismiss
            </Button>
          </div>
        </div>
      )}

      <Tabs
        value={tabIndex}
        onChange={(_, v) => setTabIndex(v)}
        sx={{ borderBottom: 1, borderColor: "#243656" }}
      >
        <Tab label={`Providers (${providers.filter((p) => p.status === "SUPPORTED").length})`} />
        <Tab label={`Connections (${connections.length})`} />
        <Tab label={`Trigger Subscriptions (${subscriptions.length})`} />
      </Tabs>

      {/* TAB 0: PROVIDER CATALOG */}
      {tabIndex === 0 && (
        <div className="grid gap-4 md:grid-cols-2 lg:grid-cols-3">
          {providers.map((p) => {
            const supported = p.status === "SUPPORTED";
            const connCount = connections.filter((c) => c.provider === p.provider).length;
            return (
              <div
                key={p.provider}
                className="flex flex-col justify-between rounded-lg border border-[#243656] bg-[#0B1120] p-4"
              >
                <div className="space-y-2.5">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      {providerIcon(p.provider)}
                      <h3 className="text-sm font-semibold text-[#F1F5FA]">{p.displayName}</h3>
                    </div>
                    <span
                      className={`rounded-full border px-2 py-0.5 text-[10px] font-medium ${
                        supported
                          ? "border-[#F59E3F]/50 bg-[#F59E3F]/15 text-[#F7B267]"
                          : "border-[#344D78] bg-[#070E1B] text-[#9FB1CA]"
                      }`}
                    >
                      {supported ? p.deliveryMode : "ARCHITECTURE READY"}
                    </span>
                  </div>
                  <p className="text-xs text-[#9FB1CA]">{p.notes}</p>
                  {p.supportedEvents.length > 0 && (
                    <div className="flex flex-wrap gap-1.5 pt-1">
                      {p.supportedEvents.map((ev) => (
                        <span
                          key={ev}
                          className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] text-[#CBD5E1]"
                        >
                          {ev}
                        </span>
                      ))}
                    </div>
                  )}
                </div>

                <div className="mt-4 flex items-center justify-between border-t border-[#1E2E4A] pt-3">
                  <span className="text-[11px] text-[#9FB1CA]">
                    {connCount} active connection{connCount === 1 ? "" : "s"}
                  </span>
                  {supported ? (
                    <Button
                      size="small"
                      variant="outlined"
                      startIcon={<Plug className="h-3.5 w-3.5" aria-hidden="true" />}
                      onClick={() => handleStartConnect(p.provider)}
                    >
                      {isGoogleOAuthProvider(p.provider) ? "Connect Google" : "Connect"}
                    </Button>
                  ) : (
                    <span className="text-[11px] text-[#64748B]">Deferred</span>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* TAB 1: CONNECTIONS */}
      {tabIndex === 1 && (
        <div className="space-y-4">
          <SectionHeader
            title="Authenticated App Connections"
            subtitle="All OAuth tokens and signing secrets are encrypted at rest via AES-256-GCM."
          />
          {connections.length === 0 ? (
            <EmptyState
              title="No App Connections Yet"
              description="Connect GitHub, Gmail, Google Sheets, Google Drive, or Slack from the Providers tab."
              action={
                <Button variant="outlined" size="small" onClick={() => setTabIndex(0)}>
                  Browse Providers
                </Button>
              }
            />
          ) : (
            <div className="grid gap-3 md:grid-cols-2">
              {connections.map((conn) => (
                <div
                  key={conn.id}
                  className="flex items-start justify-between gap-4 rounded-lg border border-[#243656] bg-[#0B1120] p-4"
                >
                  <div className="space-y-1.5">
                    <div className="flex items-center gap-2">
                      {providerIcon(conn.provider)}
                      <span className="text-sm font-semibold text-[#F1F5FA]">
                        {conn.displayName}
                      </span>
                      <StatusBadge status={conn.status} />
                    </div>
                    <p className="font-mono text-[11px] text-[#9FB1CA]">
                      {conn.provider} · {conn.externalAccountId} · {conn.authType}
                    </p>
                    {conn.tokenExpiresAt && (
                      <p className="text-[11px] text-[#9FB1CA]">
                        Token expires: {new Date(conn.tokenExpiresAt).toLocaleString()}
                      </p>
                    )}
                    {conn.lastError && (
                      <p className="text-[11px] text-rose-300">{conn.lastError}</p>
                    )}
                  </div>
                  <div className="flex items-center gap-2">
                    <Button
                      size="small"
                      variant="outlined"
                      onClick={() => openCreateSubscription(conn.id)}
                    >
                      Add Trigger
                    </Button>
                    <Button
                      size="small"
                      color="error"
                      variant="text"
                      onClick={() => setDisconnectTarget(conn)}
                      aria-label={`Disconnect ${conn.displayName}`}
                    >
                      <Trash2 className="h-4 w-4" aria-hidden="true" />
                    </Button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* TAB 2: SUBSCRIPTIONS */}
      {tabIndex === 2 && (
        <div className="space-y-4">
          <SectionHeader
            title="Connector Trigger Subscriptions"
            subtitle="Route verified provider events or polled changes directly into durable ORYNX workflow executions."
          />
          {subscriptions.length === 0 ? (
            <EmptyState
              title="No Connector Triggers Configured"
              description="Create a trigger subscription on an active connection to start automating workflows."
              action={
                <Button
                  variant="outlined"
                  size="small"
                  onClick={() => openCreateSubscription()}
                  disabled={connections.length === 0}
                >
                  Create Trigger
                </Button>
              }
            />
          ) : (
            <div className="space-y-3">
              {subscriptions.map((sub) => {
                const wf = workflowMap.get(sub.workflowId);
                const conn = connectionMap.get(sub.connectionId);
                return (
                  <div
                    key={sub.id}
                    className="rounded-lg border border-[#243656] bg-[#0B1120] p-4"
                  >
                    <div className="flex flex-wrap items-start justify-between gap-4">
                      <div className="space-y-1.5">
                        <div className="flex flex-wrap items-center gap-2">
                          {providerIcon(sub.provider)}
                          <span className="font-mono text-xs font-semibold text-[#F7B267]">
                            {sub.eventType}
                          </span>
                          <StatusBadge status={sub.enabled ? "ACTIVE" : "DISABLED"} />
                          <span className="text-xs text-[#9FB1CA]">
                            → Workflow:{" "}
                            <Link
                              href={`/workflows/${sub.workflowId}`}
                              className="text-[#F1F5FA] underline hover:text-[#F7B267]"
                            >
                              {wf ? wf.name : `#${sub.workflowId}`}
                            </Link>
                          </span>
                        </div>
                        <p className="text-[11px] text-[#9FB1CA]">
                          Connection: {conn?.displayName ?? `#${sub.connectionId}`} · Key:{" "}
                          <code className="font-mono">{sub.subscriptionKey}</code>
                        </p>
                        {sub.ingressPath && (
                          <div className="flex items-center gap-2 text-[11px] text-[#9FB1CA]">
                            <Webhook className="h-3.5 w-3.5 text-[#F59E3F]" aria-hidden="true" />
                            <code className="font-mono text-[#CBD5E1]">
                              {API_BASE_URL}
                              {sub.ingressPath}
                            </code>
                          </div>
                        )}
                        {!sub.ingressPath && (
                          <p className="text-[11px] text-[#9FB1CA]">
                            Polling every {sub.pollIntervalSeconds}s
                            {sub.nextPollAt
                              ? ` · Next poll: ${new Date(sub.nextPollAt).toLocaleTimeString()}`
                              : ""}
                          </p>
                        )}
                        {sub.lastError && (
                          <p className="text-[11px] text-rose-300">Last error: {sub.lastError}</p>
                        )}
                      </div>

                      <div className="flex flex-wrap items-center gap-1.5">
                        <Button
                          size="small"
                          variant="outlined"
                          startIcon={<Play className="h-3 w-3" aria-hidden="true" />}
                          onClick={() => handleRunTestEvent(sub)}
                        >
                          Test
                        </Button>
                        <Button
                          size="small"
                          variant="outlined"
                          startIcon={<History className="h-3 w-3" aria-hidden="true" />}
                          onClick={() => loadDeliveries(sub, 0)}
                        >
                          Deliveries
                        </Button>
                        <Button
                          size="small"
                          variant="outlined"
                          onClick={() => handleToggleSubscription(sub)}
                        >
                          {sub.enabled ? "Disable" : "Enable"}
                        </Button>
                        <Button
                          size="small"
                          variant="text"
                          onClick={() => openEditSubscription(sub)}
                        >
                          Edit
                        </Button>
                        {sub.ingressPath && (
                          <Button
                            size="small"
                            variant="text"
                            startIcon={<RotateCw className="h-3 w-3" aria-hidden="true" />}
                            onClick={() => setRotateTarget(sub)}
                          >
                            Rotate Secret
                          </Button>
                        )}
                        <Button
                          size="small"
                          color="error"
                          variant="text"
                          onClick={() => setDeleteSubTarget(sub)}
                          aria-label={`Delete subscription ${sub.subscriptionKey}`}
                        >
                          <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                        </Button>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* TENANT SECRETS SUMMARY (preserved from existing IntegrationsView) */}
      <div className="flex items-center justify-between rounded-lg border border-[#243656] bg-[#070E1B] px-4 py-3 text-xs">
        <div className="flex items-center gap-2 text-[#9FB1CA]">
          <KeyRound className="h-4 w-4 text-[#F59E3F]" aria-hidden="true" />
          <span>
            <strong className="text-[#F1F5FA]">{secrets.length}</strong> tenant vault secret
            {secrets.length === 1 ? "" : "s"} managed in Organization Vault
          </span>
        </div>
        <Link
          href="/organization"
          className="inline-flex items-center gap-1 text-[#F7B267] hover:underline"
        >
          Manage Vault <ArrowUpRight className="h-3.5 w-3.5" aria-hidden="true" />
        </Link>
      </div>

      {/* CONNECT GITHUB / SLACK MODAL */}
      <Dialog
        open={connectProvider !== null}
        onClose={() => setConnectProvider(null)}
        maxWidth="sm"
        fullWidth
      >
        <form onSubmit={handleCreateManualConnection}>
          <DialogTitle>
            Connect {connectProvider === "GITHUB" ? "GitHub App" : "Slack Workspace"}
          </DialogTitle>
          <DialogContent className="space-y-4 pt-2">
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">Connection Name</label>
              <input
                type="text"
                required
                value={connDisplayName}
                onChange={(e) => setConnDisplayName(e.target.value)}
                placeholder={connectProvider === "GITHUB" ? "ORYNX GitHub Org" : "ORYNX Engineering Slack"}
                className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                {connectProvider === "GITHUB" ? "GitHub App Installation ID" : "Slack Team / Workspace ID"}
              </label>
              <input
                type="text"
                required
                value={connExternalId}
                onChange={(e) => setConnExternalId(e.target.value)}
                placeholder={connectProvider === "GITHUB" ? "12345678" : "T01234567"}
                className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Default Signing Secret (encrypted at rest)
              </label>
              <input
                type="password"
                required
                value={connSigningSecret}
                onChange={(e) => setConnSigningSecret(e.target.value)}
                placeholder="Enter webhook signing secret"
                className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
              />
            </div>
          </DialogContent>
          <DialogActions>
            <Button onClick={() => setConnectProvider(null)}>Cancel</Button>
            <Button type="submit" variant="contained" disabled={connSubmitting}>
              {connSubmitting ? "Saving..." : "Save Connection"}
            </Button>
          </DialogActions>
        </form>
      </Dialog>

      {/* CREATE / EDIT SUBSCRIPTION MODAL */}
      <Dialog
        open={subModalOpen}
        onClose={() => setSubModalOpen(false)}
        maxWidth="sm"
        fullWidth
      >
        <form onSubmit={handleSaveSubscription}>
          <DialogTitle>
            {editingSub ? "Edit Connector Trigger" : "Create Connector Trigger"}
          </DialogTitle>
          <DialogContent className="space-y-4 pt-2">
            {!editingSub && (
              <div>
                <label className="mb-1 block text-xs text-[#9FB1CA]">Connection</label>
                <select
                  value={subConnectionId}
                  onChange={(e) => {
                    const id = Number(e.target.value);
                    setSubConnectionId(id);
                    const c = connectionMap.get(id);
                    const d = c ? providerMap.get(c.provider) : undefined;
                    setSubEventType(d?.supportedEvents[0] ?? "");
                  }}
                  className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                >
                  {connections.map((c) => (
                    <option key={c.id} value={c.id}>
                      {c.provider} — {c.displayName} ({c.externalAccountId})
                    </option>
                  ))}
                </select>
              </div>
            )}

            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">Target Workflow</label>
              <select
                value={subWorkflowId}
                onChange={(e) => setSubWorkflowId(Number(e.target.value))}
                required
                className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
              >
                <option value={0}>Select a workflow...</option>
                {workflows.map((w) => (
                  <option key={w.id} value={w.id}>
                    {w.name} (#{w.id})
                  </option>
                ))}
              </select>
            </div>

            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">Event Type</label>
              <select
                value={subEventType}
                onChange={(e) => setSubEventType(e.target.value)}
                required
                className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
              >
                {(activeSubDescriptor?.supportedEvents ?? []).map((ev) => (
                  <option key={ev} value={ev}>
                    {ev}
                  </option>
                ))}
              </select>
            </div>

            {activeSubProvider === "GITHUB" && (
              <>
                <div>
                  <label className="mb-1 block text-xs text-[#9FB1CA]">
                    Repository Filter (optional, owner/repo)
                  </label>
                  <input
                    type="text"
                    value={subConfig.repositoryFullName ?? ""}
                    onChange={(e) =>
                      setSubConfig((p) => ({ ...p, repositoryFullName: e.target.value }))
                    }
                    placeholder="orynx/orynx"
                    className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                  />
                </div>
                {subEventType === "push" && (
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">
                      Branch Filter (optional)
                    </label>
                    <input
                      type="text"
                      value={subConfig.branch ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, branch: e.target.value }))}
                      placeholder="main"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                    />
                  </div>
                )}
              </>
            )}

            {activeSubProvider === "GMAIL" && (
              <>
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Sender Filter</label>
                    <input
                      type="text"
                      value={subConfig.sender ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, sender: e.target.value }))}
                      placeholder="alerts@github.com"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Subject Filter</label>
                    <input
                      type="text"
                      value={subConfig.subject ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, subject: e.target.value }))}
                      placeholder="Invoice"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                </div>
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Label</label>
                    <input
                      type="text"
                      value={subConfig.label ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, label: e.target.value }))}
                      placeholder="INBOX"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Gmail Query</label>
                    <input
                      type="text"
                      value={subConfig.query ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, query: e.target.value }))}
                      placeholder="has:attachment"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                </div>
              </>
            )}

            {activeSubProvider === "GOOGLE_SHEETS" && (
              <>
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Spreadsheet ID *</label>
                    <input
                      type="text"
                      required
                      value={subConfig.spreadsheetId ?? ""}
                      onChange={(e) =>
                        setSubConfig((p) => ({ ...p, spreadsheetId: e.target.value }))
                      }
                      placeholder="1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs74OgvE2upms"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Worksheet Name *</label>
                    <input
                      type="text"
                      required
                      value={subConfig.worksheetName ?? ""}
                      onChange={(e) =>
                        setSubConfig((p) => ({ ...p, worksheetName: e.target.value }))
                      }
                      placeholder="Sheet1"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                </div>
                <div className="grid grid-cols-3 gap-2">
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Key Column</label>
                    <input
                      type="text"
                      value={subConfig.keyColumn ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, keyColumn: e.target.value }))}
                      placeholder="id"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Filter Column</label>
                    <input
                      type="text"
                      value={subConfig.filterColumn ?? ""}
                      onChange={(e) =>
                        setSubConfig((p) => ({ ...p, filterColumn: e.target.value }))
                      }
                      placeholder="status"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Filter Value</label>
                    <input
                      type="text"
                      value={subConfig.filterValue ?? ""}
                      onChange={(e) =>
                        setSubConfig((p) => ({ ...p, filterValue: e.target.value }))
                      }
                      placeholder="ready"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                </div>
              </>
            )}

            {activeSubProvider === "GOOGLE_DRIVE" && (
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="mb-1 block text-xs text-[#9FB1CA]">Folder ID (optional)</label>
                  <input
                    type="text"
                    value={subConfig.folderId ?? ""}
                    onChange={(e) => setSubConfig((p) => ({ ...p, folderId: e.target.value }))}
                    placeholder="root or folder ID"
                    className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                  />
                </div>
                <div>
                  <label className="mb-1 block text-xs text-[#9FB1CA]">
                    MIME Types (comma-separated)
                  </label>
                  <input
                    type="text"
                    value={subConfig.mimeTypes ?? ""}
                    onChange={(e) => setSubConfig((p) => ({ ...p, mimeTypes: e.target.value }))}
                    placeholder="application/pdf,text/csv"
                    className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                  />
                </div>
              </div>
            )}

            {activeSubProvider === "SLACK" && (
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="mb-1 block text-xs text-[#9FB1CA]">Channel ID (optional)</label>
                  <input
                    type="text"
                    value={subConfig.channelId ?? ""}
                    onChange={(e) => setSubConfig((p) => ({ ...p, channelId: e.target.value }))}
                    placeholder="C01234567"
                    className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                  />
                </div>
                {subEventType === "slack.command.received" ? (
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Slash Command</label>
                    <input
                      type="text"
                      value={subConfig.commandName ?? ""}
                      onChange={(e) =>
                        setSubConfig((p) => ({ ...p, commandName: e.target.value }))
                      }
                      placeholder="/orynx"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                    />
                  </div>
                ) : (
                  <div>
                    <label className="mb-1 block text-xs text-[#9FB1CA]">Text Prefix</label>
                    <input
                      type="text"
                      value={subConfig.textPrefix ?? ""}
                      onChange={(e) => setSubConfig((p) => ({ ...p, textPrefix: e.target.value }))}
                      placeholder="!run"
                      className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA]"
                    />
                  </div>
                )}
              </div>
            )}

            {activeSubDescriptor?.deliveryMode === "POLLING" && (
              <div>
                <label className="mb-1 block text-xs text-[#9FB1CA]">
                  Polling Interval (seconds, min 15)
                </label>
                <input
                  type="number"
                  min={15}
                  value={subPollInterval}
                  onChange={(e) => setSubPollInterval(Math.max(15, Number(e.target.value) || 60))}
                  className="w-full rounded border border-[#243656] bg-[#070E1B] px-3 py-2 font-mono text-xs text-[#F1F5FA]"
                />
              </div>
            )}
          </DialogContent>
          <DialogActions>
            <Button onClick={() => setSubModalOpen(false)}>Cancel</Button>
            <Button type="submit" variant="contained" disabled={subSubmitting}>
              {subSubmitting ? "Saving..." : editingSub ? "Save Changes" : "Create Trigger"}
            </Button>
          </DialogActions>
        </form>
      </Dialog>

      {/* CONFIRMATION DIALOGS */}
      <Dialog open={disconnectTarget !== null} onClose={() => setDisconnectTarget(null)}>
        <DialogTitle>Disconnect {disconnectTarget?.displayName}?</DialogTitle>
        <DialogContent className="text-xs text-[#9FB1CA]">
          This revokes OAuth tokens (where supported) and deletes all trigger subscriptions attached to
          this connection.
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setDisconnectTarget(null)}>Cancel</Button>
          <Button color="error" variant="contained" onClick={handleConfirmDisconnect}>
            Disconnect
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={rotateTarget !== null} onClose={() => setRotateTarget(null)}>
        <DialogTitle>Rotate Signing Secret?</DialogTitle>
        <DialogContent className="text-xs text-[#9FB1CA]">
          The previous signing secret will stop verifying new webhook deliveries immediately. Update
          your provider webhook settings with the new secret shown once after rotation.
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setRotateTarget(null)}>Cancel</Button>
          <Button variant="contained" onClick={handleConfirmRotate}>
            Rotate Secret
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={deleteSubTarget !== null} onClose={() => setDeleteSubTarget(null)}>
        <DialogTitle>Delete Subscription?</DialogTitle>
        <DialogContent className="text-xs text-[#9FB1CA]">
          Delete trigger subscription <code className="font-mono">{deleteSubTarget?.subscriptionKey}</code>?
          Its delivery history will be removed.
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setDeleteSubTarget(null)}>Cancel</Button>
          <Button color="error" variant="contained" onClick={handleConfirmDeleteSub}>
            Delete
          </Button>
        </DialogActions>
      </Dialog>

      {/* TEST EVENT DRY-RUN RESULT DIALOG */}
      <Dialog
        open={testSubTarget !== null}
        onClose={() => {
          setTestSubTarget(null);
          setTestResult(null);
        }}
        maxWidth="sm"
        fullWidth
      >
        <DialogTitle>Safe Test Event Preview (Dry-Run)</DialogTitle>
        <DialogContent className="space-y-3 text-xs">
          {!testResult ? (
            <LoadingSkeleton rows={2} height={40} />
          ) : (
            <>
              <div className="flex items-center gap-2">
                <ShieldCheck className="h-4 w-4 text-emerald-400" aria-hidden="true" />
                <span>
                  Validation:{" "}
                  <strong className={testResult.valid ? "text-emerald-300" : "text-rose-300"}>
                    {testResult.valid ? "VALID" : "INVALID"}
                  </strong>{" "}
                  ({testResult.provider} · {testResult.eventType})
                </span>
              </div>
              {testResult.issues.length > 0 && (
                <ul className="list-disc pl-5 text-rose-300">
                  {testResult.issues.map((issue, idx) => (
                    <li key={idx}>{issue}</li>
                  ))}
                </ul>
              )}
              <pre className="max-h-64 overflow-auto rounded border border-[#243656] bg-[#070E1B] p-3 font-mono text-[11px] text-[#CBD5E1]">
                {JSON.stringify(testResult.normalizedPayload, null, 2)}
              </pre>
            </>
          )}
        </DialogContent>
        <DialogActions>
          <Button
            onClick={() => {
              setTestSubTarget(null);
              setTestResult(null);
            }}
          >
            Close
          </Button>
        </DialogActions>
      </Dialog>

      {/* DELIVERY HISTORY DRAWER */}
      <Drawer
        anchor="right"
        open={historySub !== null}
        onClose={() => setHistorySub(null)}
        slotProps={{ paper: { sx: { width: { xs: "100%", sm: 540 }, bgcolor: "#0B1120", p: 3 } } }}
      >
        <div className="flex items-center justify-between border-b border-[#243656] pb-3">
          <div>
            <h2 className="text-sm font-semibold text-[#F1F5FA]">Connector Delivery History</h2>
            <p className="font-mono text-[11px] text-[#9FB1CA]">
              {historySub?.provider} · {historySub?.eventType}
            </p>
          </div>
          <Button size="small" onClick={() => setHistorySub(null)}>
            Close
          </Button>
        </div>

        <div className="mt-4 space-y-3">
          {deliveriesLoading ? (
            <LoadingSkeleton rows={4} height={54} />
          ) : deliveries.length === 0 ? (
            <EmptyState
              title="No Deliveries Yet"
              description="Inbound webhooks and polled events will appear here with execution linkage."
            />
          ) : (
            deliveries.map((d) => (
              <div
                key={d.id}
                className="space-y-1.5 rounded border border-[#243656] bg-[#070E1B] p-3 text-xs"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="font-mono text-[11px] text-[#CBD5E1]">{d.externalEventId}</span>
                  <span
                    className={`rounded-full border px-2 py-0.5 text-[10px] font-medium ${deliveryStatusClass(d.status)}`}
                  >
                    {d.status}
                  </span>
                </div>
                <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[#9FB1CA]">
                  <span>
                    Attempts: {d.attemptCount}/{d.maxAttempts} ·{" "}
                    {new Date(d.receivedAt).toLocaleString()}
                  </span>
                  {d.executionId && historySub && (
                    <Link
                      href={`/workflows/${historySub.workflowId}?executionId=${d.executionId}`}
                      className="inline-flex items-center gap-1 font-mono text-[#F7B267] hover:underline"
                    >
                      Execution #{d.executionId}
                      <ArrowUpRight className="h-3 w-3" aria-hidden="true" />
                    </Link>
                  )}
                </div>
                {d.failureReason && (
                  <p className="text-[11px] text-rose-300">{d.failureReason}</p>
                )}
              </div>
            ))
          )}

          {deliveriesTotalPages > 1 && historySub && (
            <div className="flex items-center justify-between pt-2 text-xs">
              <Button
                size="small"
                disabled={deliveriesPage <= 0}
                onClick={() => loadDeliveries(historySub, deliveriesPage - 1)}
              >
                Previous
              </Button>
              <span className="text-[#9FB1CA]">
                Page {deliveriesPage + 1} of {deliveriesTotalPages}
              </span>
              <Button
                size="small"
                disabled={deliveriesPage + 1 >= deliveriesTotalPages}
                onClick={() => loadDeliveries(historySub, deliveriesPage + 1)}
              >
                Next
              </Button>
            </div>
          )}
        </div>
      </Drawer>
    </div>
  );
}
