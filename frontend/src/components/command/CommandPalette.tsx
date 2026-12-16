"use client";

import Dialog from "@mui/material/Dialog";
import { useRouter } from "next/navigation";
import {
  decodeJwtProfile,
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";
import {
  Activity,
  ArrowRight,
  Command,
  GitBranch,
  LayoutGrid,
  PanelLeft,
  Search,
} from "lucide-react";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent,
} from "react";

import { animateOverlayReveal } from "@/lib/motion";
import { useUiStore } from "@/store/ui-store";
import { StatusBadge } from "@/components/ui/StatusBadge";

const TRACE_ID_REGEX = /^[0-9a-fA-F]{32}$/;

interface CommandEntry {
  id: string;
  group: "Navigation" | "Trace Lookup" | "Loaded Workflows" | "Actions";
  label: string;
  meta?: string;
  status?: string;
  onSelect: () => void;
}

export interface CommandPaletteProps {
  onSelectWorkflow?: (workflowId: number) => void;
}

export default function CommandPalette({
  onSelectWorkflow,
}: CommandPaletteProps) {
  const router = useRouter();
  const open = useUiStore((s) => s.commandPaletteOpen);
  const setOpen = useUiStore((s) => s.setCommandPaletteOpen);
  const toggleSidebar = useUiStore((s) => s.toggleSidebar);
  const workflows = useUiStore((s) => s.workspaceWorkflows);

  const [query, setQuery] = useState("");
  const [activeIndex, setActiveIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const panelRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const handleGlobalKey = (e: globalThis.KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setOpen(!open);
      }
    };
    window.addEventListener("keydown", handleGlobalKey);
    return () => window.removeEventListener("keydown", handleGlobalKey);
  }, [open, setOpen]);

  useEffect(() => {
    if (!open) return;
    const cleanup = animateOverlayReveal(panelRef.current);
    const timer = window.setTimeout(() => {
      inputRef.current?.focus();
    }, 10);
    return () => {
      cleanup();
      window.clearTimeout(timer);
    };
  }, [open]);

  const closePalette = useCallback(() => {
    setOpen(false);
    setQuery("");
    setActiveIndex(0);
  }, [setOpen]);

  const entries = useMemo<CommandEntry[]>(() => {
    const q = query.trim();
    const qLower = q.toLowerCase();
    const list: CommandEntry[] = [];

    if (TRACE_ID_REGEX.test(q) && !/^0+$/.test(q)) {
      list.push({
        id: `trace-${q}`,
        group: "Trace Lookup",
        label: `Inspect W3C Trace ${q}`,
        meta: "Open in Observability Console",
        onSelect: () => {
          closePalette();
          router.push(`/observability?traceId=${encodeURIComponent(q)}`);
        },
      });
    }

    const navItems: CommandEntry[] = [
      {
        id: "nav-workspace",
        group: "Navigation",
        label: "Go to Workspace",
        meta: "/",
        onSelect: () => {
          closePalette();
          router.push("/");
        },
      },
      {
        id: "nav-workflows",
        group: "Navigation",
        label: "Go to Workflows",
        meta: "/workflows",
        onSelect: () => {
          closePalette();
          router.push("/workflows");
        },
      },
      {
        id: "nav-schedules",
        group: "Navigation",
        label: "Go to Schedules",
        meta: "/schedules",
        onSelect: () => {
          closePalette();
          router.push("/schedules");
        },
      },
      {
        id: "nav-workers",
        group: "Navigation",
        label: "Go to Resources & Workers",
        meta: "/workers",
        onSelect: () => {
          closePalette();
          router.push("/workers");
        },
      },
      {
        id: "nav-designer",
        group: "Navigation",
        label: "Go to Workflow Designer",
        meta: "/designer",
        onSelect: () => {
          closePalette();
          router.push("/designer");
        },
      },
      {
        id: "nav-templates",
        group: "Navigation",
        label: "Go to Workflow Templates",
        meta: "/templates",
        onSelect: () => {
          closePalette();
          router.push("/templates");
        },
      },
      {
        id: "nav-integrations",
        group: "Navigation",
        label: "Go to Integrations",
        meta: "/integrations",
        onSelect: () => {
          closePalette();
          router.push("/integrations");
        },
      },
      {
        id: "nav-observability",
        group: "Navigation",
        label: "Go to Observability & Traces",
        meta: "/observability",
        onSelect: () => {
          closePalette();
          router.push("/observability");
        },
      },
      {
        id: "nav-analytics",
        group: "Navigation",
        label: "Go to Workflow Analytics",
        meta: "/analytics",
        onSelect: () => {
          closePalette();
          router.push("/analytics");
        },
      },
      ...(decodeJwtProfile(getActiveAuthToken(getStoredAuthToken())).role?.toUpperCase() === "ADMIN"
        ? [
            {
              id: "nav-organization",
              group: "Navigation" as const,
              label: "Go to Tenant & Organization",
              meta: "/organization",
              onSelect: () => {
                closePalette();
                router.push("/organization");
              },
            },
            {
              id: "nav-permissions",
              group: "Navigation" as const,
              label: "Go to RBAC & Permissions",
              meta: "/permissions",
              onSelect: () => {
                closePalette();
                router.push("/permissions");
              },
            },
            {
              id: "nav-admin",
              group: "Navigation" as const,
              label: "Go to Admin Console",
              meta: "/admin",
              onSelect: () => {
                closePalette();
                router.push("/admin");
              },
            },
          ]
        : []),
    ];

    for (const item of navItems) {
      if (
        !qLower ||
        item.label.toLowerCase().includes(qLower) ||
        item.meta?.toLowerCase().includes(qLower)
      ) {
        list.push(item);
      }
    }

    const actionItems: CommandEntry[] = [
      {
        id: "action-toggle-sidebar",
        group: "Actions",
        label: "Toggle Navigation Sidebar",
        meta: "[",
        onSelect: () => {
          toggleSidebar();
          closePalette();
        },
      },
    ];

    for (const item of actionItems) {
      if (!qLower || item.label.toLowerCase().includes(qLower)) {
        list.push(item);
      }
    }

    const matchingWorkflows = workflows
      .filter((wf) => {
        if (!qLower) return true;
        return (
          wf.name.toLowerCase().includes(qLower) ||
          String(wf.id).includes(qLower) ||
          wf.status.toLowerCase().includes(qLower)
        );
      })
      .slice(0, 6);

    for (const wf of matchingWorkflows) {
      list.push({
        id: `wf-${wf.id}`,
        group: "Loaded Workflows",
        label: `#${wf.id} ${wf.name}`,
        status: wf.status,
        onSelect: () => {
          closePalette();
          if (onSelectWorkflow) {
            onSelectWorkflow(wf.id);
          } else {
            router.push(`/?workflowId=${wf.id}`);
          }
        },
      });
    }

    return list;
  }, [query, workflows, router, toggleSidebar, onSelectWorkflow, closePalette]);

  const safeActiveIndex =
    entries.length === 0 ? 0 : Math.min(activeIndex, entries.length - 1);

  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      if (entries.length > 0) {
        setActiveIndex((prev) => (prev + 1) % entries.length);
      }
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      if (entries.length > 0) {
        setActiveIndex((prev) => (prev - 1 + entries.length) % entries.length);
      }
    } else if (e.key === "Enter") {
      e.preventDefault();
      const target = entries[safeActiveIndex];
      if (target) {
        target.onSelect();
      }
    } else if (e.key === "Escape") {
      e.preventDefault();
      closePalette();
    }
  };

  const renderIcon = (group: CommandEntry["group"], id: string) => {
    if (group === "Trace Lookup") {
      return <Activity className="h-3.5 w-3.5 text-[#F7B267]" aria-hidden="true" />;
    }
    if (group === "Loaded Workflows") {
      return <GitBranch className="h-3.5 w-3.5 text-[#F7B267]" aria-hidden="true" />;
    }
    if (id === "action-toggle-sidebar") {
      return <PanelLeft className="h-3.5 w-3.5 text-zinc-400" aria-hidden="true" />;
    }
    if (id === "nav-observability") {
      return <Activity className="h-3.5 w-3.5 text-zinc-400" aria-hidden="true" />;
    }
    return <LayoutGrid className="h-3.5 w-3.5 text-zinc-400" aria-hidden="true" />;
  };

  return (
    <Dialog
      open={open}
      onClose={closePalette}
      fullWidth
      maxWidth="sm"
      aria-label="Command palette"
      slotProps={{
        backdrop: {
          sx: {
            backgroundColor: "rgba(5, 6, 9, 0.72)",
            backdropFilter: "blur(3px)",
          },
        },
        paper: {
          sx: {
            overflow: "hidden",
            alignSelf: "flex-start",
            mt: { xs: 4, sm: 10 },
          },
        },
      }}
    >
      <div ref={panelRef} className="flex flex-col bg-[#0C1628]">
        <div className="flex items-center gap-2.5 border-b border-[#243656] px-3.5 py-2.5">
          <Search className="h-4 w-4 shrink-0 text-zinc-500" aria-hidden="true" />
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              setActiveIndex(0);
            }}
            onKeyDown={handleKeyDown}
            placeholder="Jump to route, loaded workflow, or paste 32-char W3C trace ID..."
            aria-label="Command palette search"
            aria-controls="command-palette-listbox"
            aria-activedescendant={
              entries[safeActiveIndex]
                ? `cmd-option-${safeActiveIndex}`
                : undefined
            }
            className="w-full bg-transparent text-[13px] text-[#F1F5FA] placeholder:text-zinc-500 focus:outline-none"
          />
          <kbd className="rounded border border-white/10 bg-white/[0.04] px-1.5 py-0.5 font-mono text-[10px] text-zinc-500">
            ESC
          </kbd>
        </div>

        <div
          id="command-palette-listbox"
          role="listbox"
          aria-label="Command results"
          className="max-h-[340px] overflow-y-auto p-1.5"
        >
          {entries.length === 0 ? (
            <div className="px-4 py-8 text-center">
              <p className="text-[13px] font-medium text-zinc-300">
                No matching commands
              </p>
              <p className="mt-1 text-xs text-zinc-500">
                Search routes, loaded workflows, or paste a 32-hex trace ID.
              </p>
            </div>
          ) : (
            entries.map((entry, index) => {
              const isActive = index === safeActiveIndex;
              return (
                <button
                  key={entry.id}
                  id={`cmd-option-${index}`}
                  type="button"
                  role="option"
                  aria-selected={isActive}
                  onMouseEnter={() => setActiveIndex(index)}
                  onClick={entry.onSelect}
                  className={`flex w-full items-center justify-between gap-3 rounded-md px-2.5 py-2 text-left transition-colors ${
                    isActive
                      ? "bg-[#182948] text-[#F1F5FA]"
                      : "text-[#9FB1CA] hover:bg-[#12203A]"
                  }`}
                >
                  <div className="flex min-w-0 items-center gap-2.5">
                    {renderIcon(entry.group, entry.id)}
                    <div className="min-w-0">
                      <p className="truncate text-[13px] font-medium">
                        {entry.label}
                      </p>
                      <p className="text-[11px] text-zinc-500">{entry.group}</p>
                    </div>
                  </div>

                  <div className="flex shrink-0 items-center gap-2">
                    {entry.status && <StatusBadge status={entry.status} />}
                    {entry.meta && (
                      <span className="font-mono text-[11px] text-zinc-500">
                        {entry.meta}
                      </span>
                    )}
                    {isActive && (
                      <ArrowRight
                        className="h-3.5 w-3.5 text-zinc-400"
                        aria-hidden="true"
                      />
                    )}
                  </div>
                </button>
              );
            })
          )}
        </div>

        <div className="flex items-center justify-between border-t border-[#243656] bg-[#070E1B] px-3.5 py-2 text-[11px] text-[#7489A8]">
          <div className="flex items-center gap-3">
            <span className="flex items-center gap-1">
              <kbd className="rounded border border-white/10 px-1 font-mono text-[10px]">
                ↑↓
              </kbd>
              Navigate
            </span>
            <span className="flex items-center gap-1">
              <kbd className="rounded border border-white/10 px-1 font-mono text-[10px]">
                ↵
              </kbd>
              Select
            </span>
          </div>
          <span className="flex items-center gap-1 text-zinc-500">
            <Command className="h-3 w-3" aria-hidden="true" />
            Local &amp; loaded state only
          </span>
        </div>
      </div>
    </Dialog>
  );
}
