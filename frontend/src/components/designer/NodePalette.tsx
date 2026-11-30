"use client";

import { useMemo, useState, type DragEvent } from "react";
import { Globe, Layers, Play, Plus, Search, Terminal, Zap } from "lucide-react";

import {
  TASK_TYPE_CATALOG,
  type DesignerTaskType,
} from "@/lib/designer/types";

export interface NodePaletteProps {
  onAddNode: (type: DesignerTaskType) => void;
}

function PaletteIcon({ type }: { type: DesignerTaskType }) {
  const cls = "h-3.5 w-3.5 shrink-0";
  switch (type) {
    case "HTTP_CALL":
      return <Globe className={`${cls} text-cyan-400`} aria-hidden="true" />;
    case "TRANSFORM":
      return <Layers className={`${cls} text-indigo-400`} aria-hidden="true" />;
    case "ECHO":
      return <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    case "NOOP":
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
  }
}

export default function NodePalette({ onAddNode }: NodePaletteProps) {
  const [search, setSearch] = useState("");

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return TASK_TYPE_CATALOG;
    return TASK_TYPE_CATALOG.filter(
      (item) =>
        item.label.toLowerCase().includes(q) ||
        item.type.toLowerCase().includes(q) ||
        item.description.toLowerCase().includes(q),
    );
  }, [search]);

  const handleDragStart = (
    event: DragEvent<HTMLButtonElement>,
    type: DesignerTaskType,
  ) => {
    event.dataTransfer.setData("application/orynx-task-type", type);
    event.dataTransfer.effectAllowed = "move";
  };

  return (
    <div className="flex h-full flex-col bg-[#0F1116]">
      <div className="border-b border-white/[0.06] px-3 py-2.5">
        <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
          Task Palette
        </p>
        <p className="mt-0.5 text-[11px] text-zinc-500">
          Drag onto canvas or click to add
        </p>

        <div className="relative mt-2">
          <Search
            aria-hidden="true"
            className="pointer-events-none absolute left-2.5 top-1/2 h-3 w-3 -translate-y-1/2 text-zinc-500"
          />
          <input
            type="text"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="Filter task types..."
            aria-label="Filter task types"
            className="h-7 w-full rounded-md border border-white/[0.08] bg-[#090A0D] pl-7 pr-2 text-xs text-[#EDEDEF] placeholder:text-zinc-500 focus:border-[#5E6AD2] focus:outline-none"
          />
        </div>
      </div>

      <div className="flex-1 space-y-1.5 overflow-y-auto p-2.5">
        {filtered.length === 0 ? (
          <p className="py-6 text-center text-xs text-zinc-500">
            No matching task types
          </p>
        ) : (
          filtered.map((item) => (
            <button
              key={item.type}
              type="button"
              draggable
              onDragStart={(e) => handleDragStart(e, item.type)}
              onClick={() => onAddNode(item.type)}
              className="group flex w-full flex-col rounded-md border border-white/[0.07] bg-[#090A0D] p-2.5 text-left transition-colors hover:border-white/[0.16] hover:bg-[#161922]"
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <PaletteIcon type={item.type} />
                  <span className="text-xs font-medium text-[#EDEDEF]">
                    {item.label}
                  </span>
                </div>
                <Plus
                  aria-hidden="true"
                  className="h-3.5 w-3.5 text-zinc-500 transition-colors group-hover:text-zinc-200"
                />
              </div>
              <p className="mt-1 font-mono text-[10px] text-zinc-500">
                {item.type}
              </p>
              <p className="mt-1 text-[11px] leading-4 text-zinc-400">
                {item.description}
              </p>
            </button>
          ))
        )}
      </div>

      <div className="border-t border-white/[0.06] px-3 py-2 text-[10px] leading-4 text-zinc-500">
        Root nodes (no incoming edge) start automatically. Branching uses{" "}
        <span className="font-mono text-zinc-400">when</span> predicates.
      </div>
    </div>
  );
}
