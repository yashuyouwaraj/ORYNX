"use client";

import Button from "@mui/material/Button";
import {
  CheckCircle2,
  Copy,
  KeyRound,
  Plus,
  Power,
  Trash2,
} from "lucide-react";
import { useCallback, useEffect, useState } from "react";

import { StatusBadge } from "@/components/ui/StatusBadge";
import { getActiveAuthToken, getStoredAuthToken } from "@/lib/auth/session";
import {
  API_BASE_URL,
  createHttpSyncTrigger,
  deleteHttpSyncTrigger,
  getHttpSyncTriggers,
  rotateHttpSyncTriggerKey,
  setHttpSyncTriggerEnabled,
} from "@/services/api";
import type {
  HttpSyncTrigger,
  HttpTriggerAuthMode,
  HttpTriggerMethod,
} from "@/types/httpTrigger";

const inputClass =
  "min-h-8 w-full rounded-md border border-[#344D78] bg-[#070E1B] px-2.5 py-1.5 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none";
const labelClass = "mb-1 block text-[11px] font-medium text-[#9FB1CA]";

export interface HttpSyncTriggerPanelProps {
  workflowId: number;
}

export default function HttpSyncTriggerPanel({ workflowId }: HttpSyncTriggerPanelProps) {
  const [triggers, setTriggers] = useState<HttpSyncTrigger[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [oneTimeKey, setOneTimeKey] = useState<{ triggerKey: string; value: string } | null>(null);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  const [triggerKey, setTriggerKey] = useState(`wf-${workflowId}-sync`);
  const [name, setName] = useState(`Workflow ${workflowId} Sync HTTP`);
  const [httpMethod, setHttpMethod] = useState<HttpTriggerMethod>("POST");
  const [authMode, setAuthMode] = useState<HttpTriggerAuthMode>("JWT");
  const [responseStatus, setResponseStatus] = useState("200");
  const [timeoutMs, setTimeoutMs] = useState("15000");
  const [responseFieldPath, setResponseFieldPath] = useState("");
  const [requiredFields, setRequiredFields] = useState("");

  const token = () => getActiveAuthToken(getStoredAuthToken()) ?? undefined;

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const items = await getHttpSyncTriggers(workflowId, token());
      setTriggers(items);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load HTTP sync triggers");
    } finally {
      setLoading(false);
    }
  }, [workflowId]);

  useEffect(() => {
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (!cancelled) void load();
    });
    return () => {
      cancelled = true;
    };
  }, [load]);

  const copyText = (id: string, value: string) => {
    void navigator.clipboard?.writeText(value);
    setCopiedId(id);
    window.setTimeout(() => setCopiedId((prev) => (prev === id ? null : prev)), 1500);
  };

  const handleCreate = async () => {
    setError(null);
    const key = triggerKey.trim().toLowerCase();
    if (!/^[a-z0-9][a-z0-9_-]{2,63}$/.test(key)) {
      setError("Trigger key must be 3-64 lowercase alphanumeric chars, hyphens, or underscores.");
      return;
    }
    const statusNum = Number(responseStatus);
    const timeoutNum = Number(timeoutMs);
    if (!Number.isInteger(statusNum) || statusNum < 200 || statusNum > 299) {
      setError("Response status must be 200-299.");
      return;
    }
    if (!Number.isInteger(timeoutNum) || timeoutNum < 1000 || timeoutNum > 60000) {
      setError("Timeout must be 1000-60000 ms.");
      return;
    }
    try {
      const created = await createHttpSyncTrigger(
        {
          workflowId,
          triggerKey: key,
          name: name.trim() || key,
          httpMethod,
          authMode,
          responseStatus: statusNum,
          responseTimeoutMs: timeoutNum,
          responseFieldPath: responseFieldPath.trim() || undefined,
          requiredFields: requiredFields
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean),
        },
        token(),
      );
      if (created.apiKey) {
        setOneTimeKey({ triggerKey: created.triggerKey, value: created.apiKey });
      }
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to create HTTP sync trigger");
    }
  };

  const handleToggle = async (t: HttpSyncTrigger) => {
    try {
      await setHttpSyncTriggerEnabled(t.id, !t.enabled, token());
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to update trigger");
    }
  };

  const handleRotate = async (t: HttpSyncTrigger) => {
    try {
      const rotated = await rotateHttpSyncTriggerKey(t.id, token());
      if (rotated.apiKey) {
        setOneTimeKey({ triggerKey: rotated.triggerKey, value: rotated.apiKey });
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to rotate API key");
    }
  };

  const handleDelete = async (t: HttpSyncTrigger) => {
    try {
      await deleteHttpSyncTrigger(t.id, token());
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to delete trigger");
    }
  };

  return (
    <div className="space-y-3 rounded-lg border border-[#1B2B48] bg-[#0C1628] p-3">
      <div className="flex items-center justify-between gap-2">
        <div>
          <p className="text-xs font-semibold text-[#F1F5FA]">Synchronous HTTP Triggers</p>
          <p className="text-[11px] text-[#9FB1CA]">
            Waits for workflow completion and returns mapped output (separate from async webhooks).
          </p>
        </div>
        <StatusBadge status={loading ? "RUNNING" : triggers.length > 0 ? "COMPLETED" : "PENDING"} />
      </div>

      {error && (
        <div role="alert" className="rounded border border-rose-500/40 bg-rose-950/40 px-2.5 py-1.5 text-[11px] text-rose-200">
          {error}
        </div>
      )}

      {oneTimeKey && (
        <div className="rounded border border-amber-500/40 bg-amber-950/30 p-2.5 text-[11px] text-amber-100">
          <p className="font-semibold">One-time API key for {oneTimeKey.triggerKey}</p>
          <p className="mt-0.5 text-amber-200/80">Send via X-Trigger-Key header. Shown only once.</p>
          <div className="mt-1.5 flex items-center gap-2">
            <code className="flex-1 truncate rounded bg-[#070E1B] px-2 py-1 text-[11px]">
              {oneTimeKey.value}
            </code>
            <Button
              size="small"
              variant="outlined"
              onClick={() => copyText("api-key", oneTimeKey.value)}
            >
              {copiedId === "api-key" ? <CheckCircle2 className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
            </Button>
          </div>
        </div>
      )}

      <div className="grid grid-cols-2 gap-2">
        <div>
          <label className={labelClass} htmlFor="http-sync-key">Trigger Key</label>
          <input id="http-sync-key" className={inputClass} value={triggerKey} onChange={(e) => setTriggerKey(e.target.value)} />
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-name">Name</label>
          <input id="http-sync-name" className={inputClass} value={name} onChange={(e) => setName(e.target.value)} />
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-method">Method</label>
          <select id="http-sync-method" className={inputClass} value={httpMethod} onChange={(e) => setHttpMethod(e.target.value as HttpTriggerMethod)}>
            <option value="POST">POST</option>
            <option value="GET">GET</option>
            <option value="PUT">PUT</option>
            <option value="PATCH">PATCH</option>
          </select>
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-auth">Auth Mode</label>
          <select id="http-sync-auth" className={inputClass} value={authMode} onChange={(e) => setAuthMode(e.target.value as HttpTriggerAuthMode)}>
            <option value="JWT">JWT (Bearer)</option>
            <option value="API_KEY">API Key (X-Trigger-Key)</option>
          </select>
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-status">Success Status</label>
          <input id="http-sync-status" className={inputClass} value={responseStatus} onChange={(e) => setResponseStatus(e.target.value)} />
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-timeout">Timeout (ms)</label>
          <input id="http-sync-timeout" className={inputClass} value={timeoutMs} onChange={(e) => setTimeoutMs(e.target.value)} />
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-field">Output Path (optional)</label>
          <input id="http-sync-field" className={inputClass} placeholder="taskKey.field" value={responseFieldPath} onChange={(e) => setResponseFieldPath(e.target.value)} />
        </div>
        <div>
          <label className={labelClass} htmlFor="http-sync-req">Required Body Fields</label>
          <input id="http-sync-req" className={inputClass} placeholder="orderId,amount" value={requiredFields} onChange={(e) => setRequiredFields(e.target.value)} />
        </div>
      </div>

      <Button size="small" variant="contained" startIcon={<Plus className="h-3.5 w-3.5" />} onClick={() => void handleCreate()}>
        Create Sync HTTP Trigger
      </Button>

      <div className="space-y-2 pt-1">
        {triggers.map((t) => {
          const url = `${API_BASE_URL}${t.invokePath}`;
          return (
            <div key={t.id} className="rounded border border-[#243656] bg-[#070E1B] p-2.5 text-[11px]">
              <div className="flex items-center justify-between gap-2">
                <div className="min-w-0">
                  <p className="truncate font-semibold text-[#F1F5FA]">
                    {t.httpMethod} {t.name}
                  </p>
                  <p className="truncate text-[#9FB1CA]">{t.authMode} · {t.responseStatus} · {t.responseTimeoutMs}ms</p>
                </div>
                <div className="flex items-center gap-1">
                  <Button size="small" aria-label={`Copy URL for ${t.triggerKey}`} onClick={() => copyText(`url-${t.id}`, url)}>
                    {copiedId === `url-${t.id}` ? <CheckCircle2 className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
                  </Button>
                  {t.authMode === "API_KEY" && (
                    <Button size="small" aria-label={`Rotate key for ${t.triggerKey}`} onClick={() => void handleRotate(t)}>
                      <KeyRound className="h-3.5 w-3.5" />
                    </Button>
                  )}
                  <Button size="small" aria-label={`Toggle ${t.triggerKey}`} onClick={() => void handleToggle(t)}>
                    <Power className={`h-3.5 w-3.5 ${t.enabled ? "text-emerald-400" : "text-zinc-500"}`} />
                  </Button>
                  <Button size="small" aria-label={`Delete ${t.triggerKey}`} onClick={() => void handleDelete(t)}>
                    <Trash2 className="h-3.5 w-3.5 text-rose-400" />
                  </Button>
                </div>
              </div>
              <code className="mt-1.5 block truncate rounded bg-[#0C1628] px-2 py-1 text-[10px] text-cyan-300">
                {url}
              </code>
            </div>
          );
        })}
      </div>
    </div>
  );
}
