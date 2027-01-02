"use client";

import { useCallback, useEffect, useState } from "react";
import {
  Download,
  FileText,
  HardDrive,
  RefreshCw,
  ShieldCheck,
  ShieldAlert,
  Trash2,
  Upload,
} from "lucide-react";
import {
  deleteArtifact,
  downloadArtifactBlob,
  listArtifacts,
  listRuntimes,
  uploadArtifactJson,
} from "@/services/api";
import { getStoredAuthToken } from "@/lib/auth/session";
import {
  ALLOWED_ARTIFACT_CONTENT_TYPES,
  MAX_ARTIFACT_UPLOAD_BYTES,
  formatBytes,
  runtimeStatusLabel,
  validateArtifactFileName,
} from "@/lib/artifacts/helpers";
import type { ArtifactMetadata } from "@/types/artifact";
import type { RuntimeDescriptor } from "@/types/runtime";

export default function ArtifactsView() {
  const [artifacts, setArtifacts] = useState<ArtifactMetadata[]>([]);
  const [runtimes, setRuntimes] = useState<RuntimeDescriptor[]>([]);
  const [missionFilter, setMissionFilter] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const [fileName, setFileName] = useState("");
  const [contentType, setContentType] = useState<string>("application/json");
  const [contentText, setContentText] = useState("");
  const [missionIdInput, setMissionIdInput] = useState("");
  const [uploading, setUploading] = useState(false);

  const loadAll = useCallback(async () => {
    setLoading(true);
    setError(null);
    const token = getStoredAuthToken() ?? undefined;
    try {
      const [artList, rtList] = await Promise.all([
        listArtifacts(
          missionFilter.trim() ? { missionId: missionFilter.trim() } : {},
          token,
        ),
        listRuntimes(token).catch(() => [] as RuntimeDescriptor[]),
      ]);
      setArtifacts(artList);
      setRuntimes(rtList);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load artifacts");
    } finally {
      setLoading(false);
    }
  }, [missionFilter]);

  useEffect(() => {
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (!cancelled) void loadAll();
    });
    return () => {
      cancelled = true;
    };
  }, [loadAll]);

  const handleUpload = async (e: React.FormEvent) => {
    e.preventDefault();
    setNotice(null);
    setError(null);
    const nameErr = validateArtifactFileName(fileName);
    if (nameErr) {
      setError(nameErr);
      return;
    }
    const byteLen = new TextEncoder().encode(contentText).length;
    if (byteLen > MAX_ARTIFACT_UPLOAD_BYTES) {
      setError(`Artifact exceeds max size (${formatBytes(MAX_ARTIFACT_UPLOAD_BYTES)}).`);
      return;
    }
    setUploading(true);
    try {
      const token = getStoredAuthToken() ?? undefined;
      await uploadArtifactJson(
        {
          fileName: fileName.trim(),
          contentType,
          contentText,
          missionId: missionIdInput.trim() || undefined,
        },
        token,
      );
      setFileName("");
      setContentText("");
      setNotice("Artifact stored securely with SHA-256 checksum.");
      await loadAll();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Upload failed");
    } finally {
      setUploading(false);
    }
  };

  const handleDownload = async (artifact: ArtifactMetadata) => {
    setError(null);
    try {
      const token = getStoredAuthToken() ?? undefined;
      const blob = await downloadArtifactBlob(artifact.artifactId, token);
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = artifact.fileName;
      document.body.appendChild(link);
      link.click();
      link.remove();
      URL.revokeObjectURL(url);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Download failed");
    }
  };

  const handleDelete = async (artifactId: string) => {
    setError(null);
    try {
      const token = getStoredAuthToken() ?? undefined;
      await deleteArtifact(artifactId, token);
      setNotice(`Artifact ${artifactId} deleted.`);
      await loadAll();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Delete failed");
    }
  };

  return (
    <div className="min-h-screen bg-[#070E1B] text-zinc-100 p-6 space-y-6">
      <header className="flex flex-wrap items-center justify-between gap-4 border-b border-zinc-800/80 pb-4">
        <div>
          <h1 className="text-xl font-semibold tracking-tight flex items-center gap-2">
            <HardDrive className="h-5 w-5 text-cyan-400" aria-hidden="true" />
            Artifacts & Execution Runtimes
          </h1>
          <p className="text-xs text-zinc-400 mt-1">
            Tenant-scoped mission outputs with SHA-256 verification and runtime isolation status.
          </p>
        </div>
        <button
          type="button"
          onClick={() => void loadAll()}
          className="inline-flex items-center gap-1.5 rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-1.5 text-xs hover:bg-zinc-800"
        >
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          Refresh
        </button>
      </header>

      <section aria-label="Registered execution runtimes" className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {runtimes.length === 0 ? (
          <div className="col-span-full rounded-xl border border-zinc-800 bg-zinc-950/60 p-4 text-xs text-zinc-400">
            Runtime status endpoint unavailable or no runtimes reported.
          </div>
        ) : (
          runtimes.map((rt) => (
            <article
              key={rt.runtimeId}
              className="rounded-xl border border-zinc-800/90 bg-zinc-950/70 p-4 space-y-2"
            >
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-mono font-medium text-zinc-100">{rt.runtimeType}</span>
                <span
                  className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10px] font-medium ${
                    rt.status === "AVAILABLE" && rt.isolationVerified
                      ? "bg-emerald-500/15 text-emerald-300 border border-emerald-500/30"
                      : "bg-amber-500/15 text-amber-300 border border-amber-500/30"
                  }`}
                >
                  {rt.isolationVerified ? (
                    <ShieldCheck className="h-3 w-3" aria-hidden="true" />
                  ) : (
                    <ShieldAlert className="h-3 w-3" aria-hidden="true" />
                  )}
                  {runtimeStatusLabel(rt.status, rt.isolationVerified)}
                </span>
              </div>
              <p className="text-[11px] text-zinc-400 line-clamp-2">{rt.description}</p>
              <div className="text-[10px] font-mono text-zinc-500">
                max {rt.maxMemoryMb}MB · {rt.maxTimeoutMs}ms · net:{" "}
                {rt.networkDefaultDisabled ? "off" : "policy"}
              </div>
            </article>
          ))
        )}
      </section>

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

      <section aria-label="Upload artifact" className="rounded-xl border border-zinc-800 bg-zinc-950/70 p-4">
        <h2 className="text-sm font-medium mb-3 flex items-center gap-2">
          <Upload className="h-4 w-4 text-cyan-400" aria-hidden="true" />
          Store Artifact
        </h2>
        <form onSubmit={(e) => void handleUpload(e)} className="grid gap-3 md:grid-cols-4">
          <input
            type="text"
            placeholder="File name (e.g. output.json)"
            value={fileName}
            onChange={(e) => setFileName(e.target.value)}
            aria-label="Artifact file name"
            className="rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 text-xs text-zinc-100 placeholder:text-zinc-500"
            required
          />
          <select
            value={contentType}
            onChange={(e) => setContentType(e.target.value)}
            aria-label="Artifact content type"
            className="rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 text-xs text-zinc-100"
          >
            {ALLOWED_ARTIFACT_CONTENT_TYPES.map((ct) => (
              <option key={ct} value={ct}>
                {ct}
              </option>
            ))}
          </select>
          <input
            type="text"
            placeholder="Mission ID (optional)"
            value={missionIdInput}
            onChange={(e) => setMissionIdInput(e.target.value)}
            aria-label="Mission ID"
            className="rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 text-xs text-zinc-100 placeholder:text-zinc-500"
          />
          <button
            type="submit"
            disabled={uploading}
            className="rounded-lg bg-cyan-500/90 hover:bg-cyan-400 disabled:opacity-50 px-4 py-2 text-xs font-medium text-zinc-950"
          >
            {uploading ? "Uploading..." : "Upload Artifact"}
          </button>
          <textarea
            placeholder="Paste artifact content (text/JSON/markdown)..."
            value={contentText}
            onChange={(e) => setContentText(e.target.value)}
            aria-label="Artifact text content"
            rows={3}
            className="md:col-span-4 rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 font-mono text-xs text-zinc-100 placeholder:text-zinc-500"
            required
          />
        </form>
      </section>

      <section aria-label="Stored artifacts" className="rounded-xl border border-zinc-800 bg-zinc-950/70 overflow-hidden">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-zinc-800 px-4 py-3">
          <h2 className="text-sm font-medium flex items-center gap-2">
            <FileText className="h-4 w-4 text-zinc-300" aria-hidden="true" />
            Stored Artifacts ({artifacts.length})
          </h2>
          <input
            type="text"
            placeholder="Filter by mission ID..."
            value={missionFilter}
            onChange={(e) => setMissionFilter(e.target.value)}
            aria-label="Filter artifacts by mission ID"
            className="rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-100 placeholder:text-zinc-500"
          />
        </div>
        <div className="overflow-x-auto">
          <table className="w-full text-left text-xs">
            <thead className="bg-zinc-900/70 text-zinc-400 border-b border-zinc-800">
              <tr>
                <th className="px-4 py-2.5 font-medium">File</th>
                <th className="px-4 py-2.5 font-medium">Type</th>
                <th className="px-4 py-2.5 font-medium">Size</th>
                <th className="px-4 py-2.5 font-medium">Backend</th>
                <th className="px-4 py-2.5 font-medium">SHA-256</th>
                <th className="px-4 py-2.5 font-medium">Mission</th>
                <th className="px-4 py-2.5 font-medium text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-zinc-800/70">
              {loading ? (
                <tr>
                  <td colSpan={7} className="px-4 py-8 text-center text-zinc-500">
                    Loading artifacts...
                  </td>
                </tr>
              ) : artifacts.length === 0 ? (
                <tr>
                  <td colSpan={7} className="px-4 py-8 text-center text-zinc-500">
                    No artifacts found.
                  </td>
                </tr>
              ) : (
                artifacts.map((art) => (
                  <tr key={art.artifactId} className="hover:bg-zinc-900/40">
                    <td className="px-4 py-2.5 font-medium text-zinc-100">{art.fileName}</td>
                    <td className="px-4 py-2.5 font-mono text-zinc-400">{art.contentType}</td>
                    <td className="px-4 py-2.5 font-mono text-zinc-300">{formatBytes(art.sizeBytes)}</td>
                    <td className="px-4 py-2.5 font-mono text-zinc-400">{art.storageBackend}</td>
                    <td className="px-4 py-2.5 font-mono text-[11px] text-zinc-500">
                      {art.sha256Hex.slice(0, 12)}…
                    </td>
                    <td className="px-4 py-2.5 font-mono text-zinc-400">{art.missionId ?? "—"}</td>
                    <td className="px-4 py-2.5 text-right space-x-2">
                      <button
                        type="button"
                        onClick={() => void handleDownload(art)}
                        aria-label={`Download ${art.fileName}`}
                        className="inline-flex items-center gap-1 rounded border border-zinc-700 px-2 py-1 text-[11px] hover:bg-zinc-800"
                      >
                        <Download className="h-3 w-3" aria-hidden="true" />
                        Download
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleDelete(art.artifactId)}
                        aria-label={`Delete ${art.fileName}`}
                        className="inline-flex items-center gap-1 rounded border border-red-500/40 px-2 py-1 text-[11px] text-red-300 hover:bg-red-950/40"
                      >
                        <Trash2 className="h-3 w-3" aria-hidden="true" />
                        Delete
                      </button>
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
