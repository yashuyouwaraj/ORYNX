"use client";

import Dialog from "@mui/material/Dialog";
import Drawer from "@mui/material/Drawer";
import IconButton from "@mui/material/IconButton";
import Tooltip from "@mui/material/Tooltip";
import Image from "next/image";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import {
  Activity,
  BarChart3,
  Bot,
  Building2,
  CalendarClock,
  ChevronRight,
  ClipboardList,
  Cpu,
  Database,
  GitBranch,
  Keyboard,
  Layers,
  LayoutGrid,
  LayoutTemplate,
  Lock,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  Plug,
  Search,
  Server,
  ShieldCheck,
  UserCheck,
  Webhook,
  X,
} from "lucide-react";
import { useEffect, useRef, useState, useSyncExternalStore, type ReactNode } from "react";

import CommandPalette from "@/components/command/CommandPalette";
import ApprovalPromptBanner from "@/components/hitl/ApprovalPromptBanner";
import {
  NAV_SECTIONS,
  resolveRouteContext,
} from "@/components/shell/navigation";
import { isPublicFormPath } from "@/lib/forms/helpers";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  AUTH_CHANGED_EVENT,
  buildLoginRedirectUrl,
  clearStoredAuthToken,
  decodeJwtProfile,
  getActiveAuthToken,
  getStoredAuthToken,
  isTokenExpired,
} from "@/lib/auth/session";
import { logoutUser } from "@/services/api";
import { useUiStore } from "@/store/ui-store";

export interface AppShellProps {
  children: ReactNode;
  headerActions?: ReactNode;
  onSelectWorkflow?: (workflowId: number) => void;
}

const WS_LABEL_MAP = {
  idle: "Stream idle",
  connecting: "Connecting",
  connected: "Stream live",
  reconnecting: "Reconnecting",
  unauthenticated: "Auth required",
} as const;

export default function AppShell({
  children,
  headerActions,
  onSelectWorkflow,
}: AppShellProps) {
  const pathname = usePathname() ?? "/";
  const router = useRouter();
  const sidebarCollapsed = useUiStore((s) => s.sidebarCollapsed);
  const setSidebarCollapsed = useUiStore((s) => s.setSidebarCollapsed);
  const toggleSidebar = useUiStore((s) => s.toggleSidebar);
  const mobileNavOpen = useUiStore((s) => s.mobileNavOpen);
  const setMobileNavOpen = useUiStore((s) => s.setMobileNavOpen);
  const setCommandPaletteOpen = useUiStore((s) => s.setCommandPaletteOpen);
  const shortcutsModalOpen = useUiStore((s) => s.shortcutsModalOpen);
  const setShortcutsModalOpen = useUiStore((s) => s.setShortcutsModalOpen);
  const wsStatus = useUiStore((s) => s.wsStatus);

  const [signingOut, setSigningOut] = useState(false);
  const [pendingApprovalsCount, setPendingApprovalsCount] = useState(0);
  const authHydrated = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => true,
    () => false,
  );

  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getStoredAuthToken(),
    () => null,
  );
  const activeAuthToken = getActiveAuthToken(authToken);
  const hasToken = Boolean(activeAuthToken);
  const tokenExpired = Boolean(authToken) && isTokenExpired(authToken);
  const authProfile = decodeJwtProfile(activeAuthToken);
  const isAdmin = authProfile?.role?.toUpperCase() === "ADMIN";

  useEffect(() => {
    if (!authHydrated) {
      return;
    }
    if (
      pathname === "/" ||
      pathname.startsWith("/login") ||
      pathname.startsWith("/register") ||
      isPublicFormPath(pathname)
    ) {
      return;
    }
    if (!hasToken) {
      if (authToken) {
        clearStoredAuthToken();
      }
      const search = typeof window !== "undefined" ? window.location.search : "";
      router.replace(buildLoginRedirectUrl(pathname, search));
    }
  }, [authHydrated, authToken, hasToken, pathname, router]);

  const handleSignOut = async () => {
    if (signingOut) return;
    setSigningOut(true);
    try {
      if (authToken) {
        await logoutUser(authToken);
      }
    } catch {
      // Clear local session even if token was already expired/revoked
    } finally {
      clearStoredAuthToken();
      setSigningOut(false);
      router.push("/login");
    }
  };

  const gChordTimerRef = useRef<number | null>(null);
  const gChordActiveRef = useRef(false);

  useEffect(() => {
    try {
      const saved = localStorage.getItem("orynx_sidebar_collapsed");
      if (saved === "true") {
        setSidebarCollapsed(true);
      }
    } catch {
      // Ignore storage errors
    }
  }, [setSidebarCollapsed]);

  useEffect(() => {
    const clearChord = () => {
      gChordActiveRef.current = false;
      if (gChordTimerRef.current !== null) {
        window.clearTimeout(gChordTimerRef.current);
        gChordTimerRef.current = null;
      }
    };

    const handleKey = (e: globalThis.KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const isInput =
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.tagName === "SELECT" ||
          target.isContentEditable);
      if (isInput) return;

      if (document.querySelector('[role="dialog"]')) {
        clearChord();
        return;
      }

      const keyLower = e.key.toLowerCase();
      if (gChordActiveRef.current && !e.metaKey && !e.ctrlKey && !e.altKey) {
        if (keyLower === "w") {
          e.preventDefault();
          clearChord();
          router.push("/workspace");
          return;
        }
        if (keyLower === "o") {
          e.preventDefault();
          clearChord();
          router.push("/observability");
          return;
        }
        if (keyLower === "d") {
          e.preventDefault();
          clearChord();
          router.push("/designer");
          return;
        }
        if (keyLower === "f") {
          e.preventDefault();
          clearChord();
          router.push("/workflows");
          return;
        }
        if (keyLower === "s") {
          e.preventDefault();
          clearChord();
          router.push("/schedules");
          return;
        }
        if (keyLower === "r") {
          e.preventDefault();
          clearChord();
          router.push("/workers");
          return;
        }
        if (keyLower === "t" && isAdmin) {
          e.preventDefault();
          clearChord();
          router.push("/organization");
          return;
        }
        if (keyLower === "c") {
          e.preventDefault();
          clearChord();
          router.push("/capabilities");
          return;
        }
        if (keyLower === "p" && isAdmin) {
          e.preventDefault();
          clearChord();
          router.push("/permissions");
          return;
        }
        if (keyLower === "x" && isAdmin) {
          e.preventDefault();
          clearChord();
          router.push("/admin");
          return;
        }
        if (keyLower === "l") {
          e.preventDefault();
          clearChord();
          router.push("/templates");
          return;
        }
        if (keyLower === "i") {
          e.preventDefault();
          clearChord();
          router.push("/integrations");
          return;
        }
        if (keyLower === "a") {
          e.preventDefault();
          clearChord();
          router.push("/analytics");
          return;
        }
        if (keyLower === "h") {
          e.preventDefault();
          clearChord();
          router.push("/approvals");
          return;
        }
        if (keyLower === "k") {
          e.preventDefault();
          clearChord();
          router.push("/webhooks");
          return;
        }
        if (keyLower === "e") {
          e.preventDefault();
          clearChord();
          router.push("/agents");
          return;
        }
        if (keyLower === "m") {
          e.preventDefault();
          clearChord();
          router.push("/memory");
          return;
        }
        clearChord();
      }

      if (keyLower === "g" && !e.metaKey && !e.ctrlKey && !e.altKey) {
        gChordActiveRef.current = true;
        if (gChordTimerRef.current !== null) {
          window.clearTimeout(gChordTimerRef.current);
        }
        gChordTimerRef.current = window.setTimeout(clearChord, 700);
        return;
      }

      if (e.key === "[" && !e.metaKey && !e.ctrlKey) {
        e.preventDefault();
        toggleSidebar();
      } else if (e.key === "?" && !e.metaKey && !e.ctrlKey) {
        e.preventDefault();
        setShortcutsModalOpen(true);
      }
    };
    window.addEventListener("keydown", handleKey);
    return () => {
      clearChord();
      window.removeEventListener("keydown", handleKey);
    };
  }, [toggleSidebar, setShortcutsModalOpen, router, isAdmin]);

  const routeContext = resolveRouteContext(pathname);

  const renderNavIcon = (id: string, active: boolean) => {
    const cls = `h-4 w-4 shrink-0 ${active ? "text-[#F59E3F]" : "text-[#9FB1CA] group-hover:text-[#F1F5FA]"
      }`;
    if (id === "observability") {
      return <Activity className={cls} aria-hidden="true" />;
    }
    if (id === "designer") {
      return <GitBranch className={cls} aria-hidden="true" />;
    }
    if (id === "workflows") {
      return <Layers className={cls} aria-hidden="true" />;
    }
    if (id === "schedules") {
      return <CalendarClock className={cls} aria-hidden="true" />;
    }
    if (id === "workers") {
      return <Server className={cls} aria-hidden="true" />;
    }
    if (id === "organization") {
      return <Building2 className={cls} aria-hidden="true" />;
    }
    if (id === "permissions") {
      return <Lock className={cls} aria-hidden="true" />;
    }
    if (id === "admin") {
      return <ShieldCheck className={cls} aria-hidden="true" />;
    }
    if (id === "templates") {
      return <LayoutTemplate className={cls} aria-hidden="true" />;
    }
    if (id === "integrations") {
      return <Plug className={cls} aria-hidden="true" />;
    }
    if (id === "capabilities") {
      return <Cpu className={cls} aria-hidden="true" />;
    }
    if (id === "agents") {
      return <Bot className={cls} aria-hidden="true" />;
    }
    if (id === "memory") {
      return <Database className={cls} aria-hidden="true" />;
    }
    if (id === "approvals") {
      return <UserCheck className={cls} aria-hidden="true" />;
    }
    if (id === "webhooks") {
      return <Webhook className={cls} aria-hidden="true" />;
    }
    if (id === "forms") {
      return <ClipboardList className={cls} aria-hidden="true" />;
    }
    if (id === "analytics") {
      return <BarChart3 className={cls} aria-hidden="true" />;
    }
    return <LayoutGrid className={cls} aria-hidden="true" />;
  };

  const renderSidebarContent = (collapsed: boolean, isMobile = false) => (
    <div className="flex h-full flex-col justify-between bg-[#0C1628]">
      <div>
        {/* Brand & Workspace Context */}
        <div
          className={`flex h-12 items-center border-b border-[#243656] px-3 ${collapsed && !isMobile ? "justify-center" : "justify-between"
            }`}
        >
          <Link
            href="/workspace"
            onClick={() => isMobile && setMobileNavOpen(false)}
            className="flex min-w-0 items-center gap-2.5 focus-visible:outline-none"
          >
            <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-md border border-[#F59E3F]/50 bg-[#F59E3F]/15 font-mono text-xs font-semibold text-[#F7B267]">
              <Image
              src="/assets/Neon%20Oryx%20Orbital%20App%20Icon.png"
              alt="ORYNX"
              width={32}
              height={32}
              className="h-8 w-8 rounded-lg object-contain"
            />
            </div>
            {(!collapsed || isMobile) && (
              <div className="min-w-0">
                <p className="truncate text-[13px] font-semibold leading-none tracking-tight text-[#F1F5FA]">
                  OrynX
                </p>
                <p className="mt-0.5 truncate text-[11px] leading-none text-[#7489A8]">
                  Control Plane
                </p>
              </div>
            )}
          </Link>

          {isMobile && (
            <IconButton
              aria-label="Close navigation menu"
              onClick={() => setMobileNavOpen(false)}
            >
              <X className="h-4 w-4" />
            </IconButton>
          )}
        </div>

        {/* Navigation Links */}
        <nav aria-label="Primary navigation" className="space-y-2 p-2">
          {NAV_SECTIONS.map((section, sectionIdx) => {
            const visibleItems = section.items.filter(
              (item) => !item.adminOnly || isAdmin,
            );
            if (visibleItems.length === 0) {
              return null;
            }
            return (
            <div key={section.id} className="space-y-0.5">
              {!collapsed || isMobile ? (
                <p className="px-2 pb-0.5 pt-1 text-[10px] font-semibold uppercase tracking-[0.06em] text-zinc-500">
                  {section.label}
                </p>
              ) : sectionIdx > 0 ? (
                <div className="mx-2 my-1 border-t border-[#1B2B48]" />
              ) : null}

              {visibleItems.map((item) => {
                const active =
                  item.href === "/workspace"
                    ? pathname === "/workspace"
                    : pathname.startsWith(item.href);
                const showPendingBadge =
                  item.id === "approvals" && pendingApprovalsCount > 0;
                const linkEl = (
                  <Link
                    key={item.id}
                    href={item.href}
                    onClick={() => isMobile && setMobileNavOpen(false)}
                    aria-current={active ? "page" : undefined}
                    className={`group flex items-center gap-2.5 rounded-md px-2.5 py-1.5 text-[13px] font-medium transition-colors ${collapsed && !isMobile ? "justify-center px-0" : ""
                      } ${active
                        ? "border-l-2 border-[#F59E3F] bg-[#182948] text-[#F1F5FA]"
                        : "border-l-2 border-transparent text-[#9FB1CA] hover:bg-[#12203A] hover:text-[#F1F5FA]"
                      }`}
                  >
                    {renderNavIcon(item.id, active)}
                    {(!collapsed || isMobile) && (
                      <>
                        <span className="min-w-0 flex-1 truncate">{item.label}</span>
                        {showPendingBadge && (
                          <span
                            aria-label={`${pendingApprovalsCount} pending approvals`}
                            className="rounded-full border border-amber-500/40 bg-amber-500/15 px-1.5 py-0.2 font-mono text-[10px] font-semibold tabular-nums text-amber-300"
                          >
                            {pendingApprovalsCount}
                          </span>
                        )}
                      </>
                    )}
                  </Link>
                );

                if (collapsed && !isMobile) {
                  return (
                    <Tooltip key={item.id} title={item.label} placement="right">
                      {linkEl}
                    </Tooltip>
                  );
                }
                return linkEl;
              })}
            </div>
            );
          })}
        </nav>
      </div>

      {/* Footer: Auth Context, Shortcuts & Collapse */}
      <div className="border-t border-[#243656] p-2">
        <div
          className={`mb-1.5 flex items-center gap-2 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 py-2 ${collapsed && !isMobile ? "justify-center px-1" : ""
            }`}
        >
          <ShieldCheck
            aria-hidden="true"
            className={`h-3.5 w-3.5 shrink-0 ${hasToken ? "text-[#5CC293]" : "text-[#7489A8]"
              }`}
          />
          {(!collapsed || isMobile) && (
            <div className="min-w-0 flex-1">
              <div className="flex items-center justify-between gap-1.5">
                <p className="truncate text-[11px] font-medium text-zinc-300">
                  {hasToken ? "Session Active" : "Guest / Unauthenticated"}
                </p>
                {hasToken && authProfile.role && (
                  <span
                    className={`rounded px-1.5 py-0.5 font-mono text-[9px] font-semibold uppercase tracking-wider ${
                      isAdmin
                        ? "border border-[#F59E3F]/40 bg-[#F59E3F]/15 text-[#F7B267]"
                        : "border border-[#243656] bg-[#12203A] text-[#9FB1CA]"
                    }`}
                  >
                    {authProfile.role}
                  </span>
                )}
              </div>
              <p className="truncate font-mono text-[10px] text-zinc-500">
                {hasToken ? (authProfile.email ?? "Bearer JWT") : "No local token"}
              </p>
              <div className="mt-1.5 flex items-center gap-2 text-[11px]">
                {hasToken ? (
                  <button
                    type="button"
                    onClick={handleSignOut}
                    disabled={signingOut}
                    className="font-medium text-[#F7B267] hover:underline disabled:opacity-60"
                  >
                    {signingOut ? "Signing out..." : "Sign out"}
                  </button>
                ) : (
                  <>
                    <Link
                      href="/login"
                      className="font-medium text-[#F7B267] hover:underline"
                    >
                      Sign in
                    </Link>
                    <span className="text-zinc-600">·</span>
                    <Link
                      href="/register"
                      className="text-zinc-400 hover:text-zinc-200 hover:underline"
                    >
                      Register
                    </Link>
                  </>
                )}
              </div>
            </div>
          )}
        </div>

        <div
          className={`flex items-center ${collapsed && !isMobile ? "flex-col gap-1" : "justify-between"
            }`}
        >
          <Tooltip title="Keyboard shortcuts (?)">
            <IconButton
              aria-label="Keyboard shortcuts"
              onClick={() => setShortcutsModalOpen(true)}
            >
              <Keyboard className="h-3.5 w-3.5" />
            </IconButton>
          </Tooltip>

          {!isMobile && (
            <Tooltip
              title={collapsed ? "Expand sidebar ([)" : "Collapse sidebar ([)"}
            >
              <IconButton
                aria-label={collapsed ? "Expand sidebar" : "Collapse sidebar"}
                onClick={toggleSidebar}
              >
                {collapsed ? (
                  <PanelLeftOpen className="h-3.5 w-3.5" />
                ) : (
                  <PanelLeftClose className="h-3.5 w-3.5" />
                )}
              </IconButton>
            </Tooltip>
          )}
        </div>
      </div>
    </div>
  );

  return (
    <div className="flex min-h-screen bg-[#070E1B] text-[#F1F5FA]">
      {/* Skip to content link for keyboard accessibility */}
      <a
        href="#orynx-main-content"
        className="sr-only focus:not-sr-only focus:fixed focus:left-3 focus:top-3 focus:z-50 focus:rounded-md focus:bg-[#F59E3F] focus:px-3 focus:py-1.5 focus:text-xs focus:font-medium focus:text-[#070E1B] font-semibold"
      >
        Skip to main content
      </a>

      {/* Desktop Sidebar */}
      <aside
        aria-label="Sidebar"
        className={`hidden shrink-0 border-r border-[#243656] bg-[#0C1628] transition-[width] duration-150 ease-out lg:sticky lg:top-0 lg:block lg:h-screen ${sidebarCollapsed ? "lg:w-[56px]" : "lg:w-[228px]"
          }`}
      >
        {renderSidebarContent(sidebarCollapsed, false)}
      </aside>

      {/* Mobile Navigation Drawer */}
      <Drawer
        open={mobileNavOpen}
        onClose={() => setMobileNavOpen(false)}
        ModalProps={{ keepMounted: true }}
        sx={{
          display: { xs: "block", lg: "none" },
          "& .MuiDrawer-paper": { width: 248 },
        }}
      >
        {renderSidebarContent(false, true)}
      </Drawer>

      {/* Main Column */}
      <div className="flex min-w-0 flex-1 flex-col">
        {/* Top Bar */}
        <header className="sticky top-0 z-20 flex h-12 shrink-0 items-center justify-between gap-3 border-b border-[#243656] bg-[#070E1B]/95 px-4 backdrop-blur-sm sm:px-6">
          <div className="flex min-w-0 items-center gap-2.5">
            <IconButton
              aria-label="Open navigation menu"
              onClick={() => setMobileNavOpen(true)}
              sx={{ display: { xs: "inline-flex", lg: "none" } }}
            >
              <Menu className="h-4 w-4" />
            </IconButton>

            <div className="flex min-w-0 items-center gap-1.5 text-xs">
              <span className="hidden text-zinc-500 sm:inline">OrynX</span>
              <ChevronRight
                aria-hidden="true"
                className="hidden h-3 w-3 text-zinc-600 sm:inline"
              />
              <span className="truncate font-medium text-zinc-300">
                {routeContext.section}
              </span>
              <ChevronRight
                aria-hidden="true"
                className="h-3 w-3 text-zinc-600"
              />
              <span className="truncate text-zinc-400">
                {routeContext.title}
              </span>
            </div>
          </div>

          <div className="flex shrink-0 items-center gap-2.5">
            <button
              type="button"
              onClick={() => setCommandPaletteOpen(true)}
              aria-label="Open command palette"
              className="flex h-7 items-center gap-2 rounded-md border border-[#243656] bg-[#0C1628] px-2.5 text-xs text-[#9FB1CA] transition-colors hover:border-[#344D78] hover:bg-[#12203A] hover:text-[#F1F5FA]"
            >
              <Search className="h-3.5 w-3.5 text-zinc-500" aria-hidden="true" />
              <span className="hidden sm:inline">Search or jump...</span>
              <kbd className="rounded border border-white/10 bg-white/[0.04] px-1 font-mono text-[10px] text-zinc-500">
                Ctrl K
              </kbd>
            </button>

            <div className="hidden sm:block">
              <StatusBadge
                status={wsStatus}
                label={WS_LABEL_MAP[wsStatus]}
              />
            </div>

            {headerActions}
          </div>
        </header>

        {/* Main Content Area */}
        <main
          id="orynx-main-content"
          className="mx-auto w-full max-w-[1440px] flex-1 px-4 py-5 sm:px-6"
        >
          {!hasToken && pathname !== "/" ? (
            <div className="mx-auto my-12 max-w-md rounded-xl border border-[#243656] bg-[#0C1628] p-6 text-center shadow-xl">
              <div className="mx-auto mb-3 flex h-10 w-10 items-center justify-center rounded-lg border border-[#F59E3F]/40 bg-[#F59E3F]/15 text-[#F7B267]">
                <Lock className="h-5 w-5" aria-hidden="true" />
              </div>
              <h1 className="text-base font-semibold text-[#F1F5FA]">
                {tokenExpired ? "Session expired" : "Redirecting to sign in..."}
              </h1>
              <p className="mt-1.5 text-xs leading-5 text-[#9FB1CA]">
                {tokenExpired
                  ? "Your JWT session has expired. Sign in again to continue working in OrynX."
                  : "This workspace route requires an authenticated OrynX session."}
              </p>
              <div className="mt-5 flex items-center justify-center gap-2.5">
                <Link
                  href={buildLoginRedirectUrl(pathname)}
                  className="rounded-md bg-[#F59E3F] px-4 py-2 text-xs font-medium text-[#070E1B] font-semibold transition-colors hover:bg-[#D98226]"
                >
                  Sign in
                </Link>
                <Link
                  href={`/register?next=${encodeURIComponent(pathname)}`}
                  className="rounded-md border border-[#243656] bg-[#070E1B] px-4 py-2 text-xs font-medium text-[#F1F5FA] transition-colors hover:bg-[#12203A]"
                >
                  Register
                </Link>
              </div>
            </div>
          ) : (
            children
          )}
        </main>
      </div>

      {/* Command Palette */}
      <CommandPalette onSelectWorkflow={onSelectWorkflow} />

      {/* Non-blocking pending approval prompt */}
      <ApprovalPromptBanner
        authToken={activeAuthToken}
        pathname={pathname}
        onPendingCountChange={setPendingApprovalsCount}
      />

      {/* Keyboard Shortcuts Reference Dialog */}
      <Dialog
        open={shortcutsModalOpen}
        onClose={() => setShortcutsModalOpen(false)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="orynx-shortcuts-dialog-title"
      >
        <div className="bg-[#0C1628] p-4">
          <div className="flex items-center justify-between border-b border-[#243656] pb-2.5">
            <h2
              id="orynx-shortcuts-dialog-title"
              className="text-sm font-semibold text-[#F1F5FA]"
            >
              Keyboard Shortcuts
            </h2>
            <IconButton
              aria-label="Close shortcuts dialog"
              onClick={() => setShortcutsModalOpen(false)}
            >
              <X className="h-3.5 w-3.5" />
            </IconButton>
          </div>
          <div className="mt-3 space-y-2 text-xs">
            {[
              { keys: "Ctrl / Cmd + K", desc: "Open Command Palette" },
              { keys: "G then W", desc: "Go to Workspace" },
              { keys: "G then F", desc: "Go to Workflows" },
              { keys: "G then S", desc: "Go to Schedules" },
              { keys: "G then R", desc: "Go to Resources & Workers" },
              { keys: "G then D", desc: "Go to Workflow Designer" },
              { keys: "G then O", desc: "Go to Observability & Traces" },
              { keys: "G then T", desc: "Go to Tenant & Organization" },
              { keys: "G then P", desc: "Go to RBAC & Permissions" },
              { keys: "G then L", desc: "Go to Workflow Templates" },
              { keys: "G then I", desc: "Go to Integrations" },
              { keys: "G then A", desc: "Go to Workflow Analytics" },
              { keys: "[", desc: "Toggle navigation sidebar" },
              { keys: "?", desc: "Show keyboard shortcuts" },
              { keys: "Esc", desc: "Close active modal or palette" },
            ].map((item) => (
              <div
                key={item.keys}
                className="flex items-center justify-between py-1"
              >
                <span className="text-[#9FB1CA]">{item.desc}</span>
                <kbd className="rounded border border-[#243656] bg-[#12203A] px-2 py-0.5 font-mono text-[11px] text-[#F1F5FA]">
                  {item.keys}
                </kbd>
              </div>
            ))}
          </div>
        </div>
      </Dialog>
    </div>
  );
}
