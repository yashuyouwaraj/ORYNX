"use client";

import { useCallback, useEffect, useState } from "react";
import { Blocks, CheckCircle2, RefreshCw, ShieldAlert, ShieldCheck } from "lucide-react";
import {
  activatePlugin,
  deactivatePlugin,
  getCapabilityCompatibility,
  installPlugin,
  listPlugins,
} from "@/services/api";
import { getStoredAuthToken } from "@/lib/auth/session";
import { formatResolutionChain, trustTierLabel } from "@/lib/marketplace/helpers";
import type { CapabilityCompatibilityEntry, PluginCatalogItem } from "@/types/plugin";

export default function MarketplaceView() {
  const [plugins, setPlugins] = useState<PluginCatalogItem[]>([]);
  const [compat, setCompat] = useState<CapabilityCompatibilityEntry[]>([]);
  const [search, setSearch] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const loadData = useCallback(async () => {
    setLoading(true);
    setError(null);
    const token = getStoredAuthToken() ?? undefined;
    try {
      const [pluginList, compatList] = await Promise.all([
        listPlugins({}, token),
        getCapabilityCompatibility(token).catch(() => [] as CapabilityCompatibilityEntry[]),
      ]);
      setPlugins(pluginList);
      setCompat(compatList);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load marketplace");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (!cancelled) void loadData();
    });
    return () => {
      cancelled = true;
    };
  }, [loadData]);

  const handleInstall = async (plugin: PluginCatalogItem) => {
    setError(null);
    setNotice(null);
    try {
      await installPlugin(plugin.pluginKey, { version: plugin.version }, getStoredAuthToken() ?? undefined);
      setNotice(`Installed ${plugin.pluginKey}@${plugin.version}. External actions remain unauthorized until explicitly approved.`);
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Install failed");
    }
  };

  const handleToggle = async (plugin: PluginCatalogItem) => {
    setError(null);
    setNotice(null);
    const token = getStoredAuthToken() ?? undefined;
    try {
      if (plugin.installationStatus === "ACTIVE") {
        await deactivatePlugin(plugin.pluginKey, undefined, token);
        setNotice(`Deactivated ${plugin.pluginKey}.`);
      } else {
        await activatePlugin(plugin.pluginKey, undefined, token);
        setNotice(`Activated ${plugin.pluginKey}.`);
      }
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Status update failed");
    }
  };

  const filtered = plugins.filter((p) => {
    const q = search.trim().toLowerCase();
    if (!q) return true;
    return (
      p.pluginKey.toLowerCase().includes(q) ||
      p.displayName.toLowerCase().includes(q) ||
      p.capabilities.some((c) => c.toLowerCase().includes(q))
    );
  });

  return (
    <div className="min-h-screen bg-[#070E1B] text-zinc-100 p-6 space-y-6">
      <header className="flex flex-wrap items-center justify-between gap-4 border-b border-zinc-800/80 pb-4">
        <div>
          <h1 className="text-xl font-semibold tracking-tight flex items-center gap-2">
            <Blocks className="h-5 w-5 text-[#F59E3F]" aria-hidden="true" />
            Plugin Marketplace & Capability Chains
          </h1>
          <p className="text-xs text-zinc-400 mt-1">
            Installing a plugin never silently authorizes external actions or bypasses HITL governance.
          </p>
        </div>
        <button
          type="button"
          onClick={() => void loadData()}
          className="inline-flex items-center gap-1.5 rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-1.5 text-xs hover:bg-zinc-800"
        >
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          Refresh
        </button>
      </header>

      {error && (
        <div role="alert" className="rounded-lg border border-red-500/40 bg-red-950/40 px-4 py-2.5 text-xs text-red-200">
          {error}
        </div>
      )}
      {notice && (
        <div role="status" className="rounded-lg border border-emerald-500/40 bg-emerald-950/30 px-4 py-2.5 text-xs text-emerald-200">
          {notice}
        </div>
      )}

      <div className="flex items-center gap-3">
        <input
          type="text"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          placeholder="Search plugins or capabilities..."
          aria-label="Search plugins"
          className="w-full max-w-md rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 text-xs text-zinc-100 placeholder:text-zinc-500"
        />
      </div>

      <section aria-label="Plugin catalog" className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
        {loading ? (
          <div className="col-span-full text-xs text-zinc-400 py-8 text-center">Loading marketplace...</div>
        ) : filtered.length === 0 ? (
          <div className="col-span-full rounded-xl border border-zinc-800 bg-zinc-950/60 p-6 text-xs text-zinc-400 text-center">
            No plugins registered for this organization yet.
          </div>
        ) : (
          filtered.map((plugin) => (
            <article
              key={`${plugin.pluginKey}@${plugin.version}`}
              className="rounded-xl border border-zinc-800 bg-zinc-950/70 p-4 flex flex-col gap-3"
            >
              <div className="flex items-start justify-between gap-2">
                <div>
                  <h2 className="text-sm font-medium text-zinc-100">{plugin.displayName}</h2>
                  <p className="text-[11px] font-mono text-zinc-500">
                    {plugin.pluginKey}@{plugin.version} · {plugin.visibility}
                  </p>
                </div>
                <span
                  className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10px] font-medium ${
                    plugin.trustTier === "VERIFIED"
                      ? "bg-emerald-500/15 text-emerald-300 border border-emerald-500/30"
                      : "bg-amber-500/15 text-amber-300 border border-amber-500/30"
                  }`}
                >
                  {plugin.trustTier === "VERIFIED" ? (
                    <ShieldCheck className="h-3 w-3" aria-hidden="true" />
                  ) : (
                    <ShieldAlert className="h-3 w-3" aria-hidden="true" />
                  )}
                  {trustTierLabel(plugin.trustTier)}
                </span>
              </div>

              {plugin.description && <p className="text-xs text-zinc-400">{plugin.description}</p>}

              <div className="space-y-1.5 text-[11px]">
                <div className="text-zinc-500">
                  Capabilities:{" "}
                  <span className="font-mono text-zinc-300">{plugin.capabilities.join(", ") || "—"}</span>
                </div>
                <div className="text-zinc-500">
                  Permissions:{" "}
                  <span className="font-mono text-amber-200/90">{plugin.permissions.join(", ") || "none"}</span>
                </div>
                <div className="text-zinc-500">
                  Runtime: <span className="font-mono text-zinc-300">{plugin.requiredRuntimeType ?? "any"}</span>
                </div>
                <div className="text-zinc-500">
                  External actions:{" "}
                  <span className="font-mono text-zinc-300">
                    {plugin.externalActionsAuthorized ? "Authorized" : "Denied by default"}
                  </span>
                </div>
              </div>

              <div className="mt-auto pt-2 flex items-center gap-2">
                {!plugin.installationStatus || plugin.installationStatus === "UNINSTALLED" ? (
                  <button
                    type="button"
                    onClick={() => void handleInstall(plugin)}
                    className="rounded-lg bg-[#F59E3F] hover:bg-[#F7B267] px-3 py-1.5 text-xs font-medium text-zinc-950"
                  >
                    Install
                  </button>
                ) : (
                  <button
                    type="button"
                    onClick={() => void handleToggle(plugin)}
                    className="inline-flex items-center gap-1 rounded-lg border border-zinc-700 bg-zinc-900 hover:bg-zinc-800 px-3 py-1.5 text-xs"
                  >
                    <CheckCircle2 className="h-3.5 w-3.5 text-emerald-400" aria-hidden="true" />
                    {plugin.installationStatus === "ACTIVE" ? "Deactivate" : "Activate"}
                  </button>
                )}
              </div>
            </article>
          ))
        )}
      </section>

      <section aria-label="Capability resolution compatibility" className="rounded-xl border border-zinc-800 bg-zinc-950/70 overflow-hidden">
        <div className="border-b border-zinc-800 px-4 py-3 text-sm font-medium">
          Capability → Skill → Tool → Runtime Matrix ({compat.length})
        </div>
        <div className="overflow-x-auto">
          <table className="w-full text-left text-xs">
            <thead className="bg-zinc-900/70 text-zinc-400 border-b border-zinc-800">
              <tr>
                <th className="px-4 py-2 font-medium">Chain</th>
                <th className="px-4 py-2 font-medium">Required Capability</th>
                <th className="px-4 py-2 font-medium">Risk</th>
                <th className="px-4 py-2 font-medium">Runtime Status</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-zinc-800/70">
              {compat.length === 0 ? (
                <tr>
                  <td colSpan={4} className="px-4 py-6 text-center text-zinc-500">
                    No active skills registered yet.
                  </td>
                </tr>
              ) : (
                compat.map((row) => (
                  <tr key={`${row.capabilityKey}:${row.skillKey}`}>
                    <td className="px-4 py-2 font-mono text-zinc-200">
                      {formatResolutionChain([
                        row.capabilityKey,
                        row.skillKey,
                        row.toolKey,
                        row.matchedRuntimeId ?? "unresolved",
                      ])}
                    </td>
                    <td className="px-4 py-2 font-mono text-zinc-400">{row.requiredRuntimeCapability}</td>
                    <td className="px-4 py-2 font-mono text-amber-300">{row.riskLevel}</td>
                    <td className="px-4 py-2 font-mono text-zinc-300">
                      {row.available ? "AVAILABLE" : row.runtimeStatus}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
