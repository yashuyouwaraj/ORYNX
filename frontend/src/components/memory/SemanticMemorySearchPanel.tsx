"use client";

import { AlertCircle, Search, Sparkles } from "lucide-react";
import { useEffect, useState } from "react";

import { getSemanticMemoryStatus, searchSemanticMemory } from "@/services/api";
import type {
  MemoryScope,
  SemanticIndexStatus,
  SemanticSearchResultItem,
} from "@/types/memory";

interface Props {
  authToken: string;
}

export default function SemanticMemorySearchPanel({ authToken }: Props) {
  const [status, setStatus] = useState<SemanticIndexStatus | null>(null);
  const [query, setQuery] = useState("");
  const [scope, setScope] = useState<"" | MemoryScope>("");
  const [hybrid, setHybrid] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [results, setResults] = useState<SemanticSearchResultItem[] | null>(null);

  useEffect(() => {
    if (!authToken) return;
    let cancelled = false;
    getSemanticMemoryStatus(authToken)
      .then((s) => {
        if (!cancelled) setStatus(s);
      })
      .catch(() => {
        if (!cancelled) setStatus(null);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken]);

  const handleSearch = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!query.trim()) return;
    setLoading(true);
    setError(null);
    setResults(null);
    try {
      const res = await searchSemanticMemory(
        {
          query: query.trim(),
          scope: scope || undefined,
          hybridRanking: hybrid,
          topK: 10,
        },
        authToken,
      );
      setResults(res.results);
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : "Semantic memory search unavailable.",
      );
    } finally {
      setLoading(false);
    }
  };

  const liveReady =
    Boolean(status?.semanticEnabled) &&
    Boolean(status?.embeddingProviderAvailable) &&
    Boolean(status?.qdrantHealthy);

  return (
    <section className="rounded-lg border border-[#243656] bg-[#0B1424] p-4 space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <Sparkles className="h-4 w-4 text-[#F59E3F]" />
          <h2 className="text-xs font-semibold uppercase tracking-wider text-[#F1F5FA]">
            Semantic Vector Search (Qdrant)
          </h2>
        </div>
        <span
          className={`rounded-full border px-2 py-0.5 text-[11px] ${
            liveReady
              ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
              : "border-amber-500/40 bg-amber-500/10 text-amber-300"
          }`}
        >
          {liveReady
            ? `${status?.embeddingProvider} · ${status?.embeddingModel}`
            : "Live embedding provider deferred"}
        </span>
      </div>

      {status && (
        <div className="flex flex-wrap gap-4 text-[11px] text-[#9FB1CA]">
          <span>Collection: {status.collectionName}</span>
          <span>Qdrant: {status.qdrantHealthy ? "READY" : "OFFLINE"}</span>
          <span>
            Outbox: {status.outboxPending} pending · {status.outboxProcessing ?? 0} processing ·{" "}
            {status.outboxFailed} failed · {status.outboxCompleted} indexed
          </span>
        </div>
      )}

      <form onSubmit={handleSearch} className="flex flex-wrap items-center gap-2">
        <input
          type="text"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
          placeholder="Search memories semantically (e.g. deployment rollback policy)..."
          className="h-9 min-w-[240px] flex-1 rounded-md border border-[#243656] bg-[#070E1B] px-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
        />
        <select
          aria-label="Semantic search scope"
          value={scope}
          onChange={(e) => setScope(e.target.value as "" | MemoryScope)}
          className="h-9 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="">All scopes</option>
          <option value="ORG">ORG</option>
          <option value="WORKFLOW">WORKFLOW</option>
          <option value="AGENT">AGENT</option>
          <option value="EXECUTION">EXECUTION</option>
        </select>
        <label className="flex items-center gap-1.5 text-xs text-[#9FB1CA]">
          <input
            type="checkbox"
            checked={hybrid}
            onChange={(e) => setHybrid(e.target.checked)}
          />
          Hybrid
        </label>
        <button
          type="submit"
          disabled={loading || !query.trim()}
          className="inline-flex h-9 items-center gap-1.5 rounded-md bg-[#F59E3F] px-3 text-xs font-medium text-[#070E1B] hover:bg-[#F7B267] disabled:opacity-50"
        >
          <Search className="h-3.5 w-3.5" />
          {loading ? "Searching..." : "Search"}
        </button>
      </form>

      {error && (
        <div className="flex items-center gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
          <AlertCircle className="h-3.5 w-3.5 shrink-0" />
          <span>{error}</span>
        </div>
      )}

      {results && results.length === 0 && (
        <p className="text-xs text-[#9FB1CA]">No matching authorized memories found.</p>
      )}

      {results && results.length > 0 && (
        <ul className="space-y-2">
          {results.map((item) => (
            <li
              key={item.memoryId}
              className="rounded-md border border-[#243656] bg-[#070E1B] p-3 text-xs"
            >
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="font-mono text-[#F1F5FA]">
                  [{item.scope}] {item.memoryKey}
                </span>
                <span className="text-[11px] text-[#9FB1CA]">
                  score {item.finalScore.toFixed(3)} (vec {item.vectorScore.toFixed(3)})
                  {item.sourceAgentKey ? ` · agent ${item.sourceAgentKey}` : ""}
                </span>
              </div>
              {item.tags.length > 0 && (
                <p className="mt-1 text-[11px] text-[#7489A8]">
                  Tags: {item.tags.join(", ")}
                </p>
              )}
              <pre className="mt-1.5 overflow-x-auto text-[11px] text-[#CBD5E1]">
                {JSON.stringify(item.value, null, 2)}
              </pre>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
