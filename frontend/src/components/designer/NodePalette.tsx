"use client";

import { useMemo, useState, type DragEvent } from "react";
import {
  Clock,
  Code2,
  FileSpreadsheet,
  GitBranch,
  GitMerge,
  Globe,
  Layers,
  Play,
  Plus,
  Repeat,
  Search,
  Split,
  Terminal,
  UserCheck,
  Workflow,
  Zap,
} from "lucide-react";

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
    case "GOOGLE_CONNECTOR":
      return <Layers className={`${cls} text-cyan-300`} aria-hidden="true" />;
    case "HUMAN_WAIT":
      return <UserCheck className={`${cls} text-amber-300`} aria-hidden="true" />;
    case "TRANSFORM":
      return <Layers className={`${cls} text-[#F7B267]`} aria-hidden="true" />;
    case "ECHO":
      return <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    case "NOOP":
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
    case "IF_ELSE":
      return <GitBranch className={`${cls} text-[#F7B267]`} aria-hidden="true" />;
    case "SWITCH":
      return <Split className={`${cls} text-cyan-300`} aria-hidden="true" />;
    case "MERGE":
      return <GitMerge className={`${cls} text-emerald-300`} aria-hidden="true" />;
    case "LOOP":
      return <Repeat className={`${cls} text-[#F59E3F]`} aria-hidden="true" />;
    case "WAIT":
      return <Clock className={`${cls} text-amber-300`} aria-hidden="true" />;
    case "CALL_WORKFLOW":
      return <Workflow className={`${cls} text-cyan-400`} aria-hidden="true" />;
    case "DATA_MAP":
      return <Layers className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "CSV_PARSE":
      return <FileSpreadsheet className={`${cls} text-emerald-300`} aria-hidden="true" />;
    case "HTML_EXTRACT":
      return <Code2 className={`${cls} text-amber-200`} aria-hidden="true" />;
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
    <div className="flex h-full flex-col bg-[#0C1628]">
      <div className="border-b border-[#1B2B48] px-3 py-2.5">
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
            className="h-7 w-full rounded-md border border-[#243656] bg-[#070E1B] pl-7 pr-2 text-xs text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none"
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
              className="group flex w-full flex-col rounded-md border border-[#243656] bg-[#070E1B] p-2.5 text-left transition-colors hover:border-white/[0.16] hover:bg-[#12203A]"
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <PaletteIcon type={item.type} />
                  <span className="text-xs font-medium text-[#F1F5FA]">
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

      <div className="border-t border-[#1B2B48] px-3 py-2 text-[10px] leading-4 text-zinc-500">
        Root nodes (no incoming edge) start automatically. Branching uses{" "}
        <span className="font-mono text-zinc-400">when</span> predicates.
      </div>
    </div>
  );
}
