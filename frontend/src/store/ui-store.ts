import { create } from "zustand";
import type { Workflow } from "@/types/workflow";

export type WebSocketConnectionStatus =
  | "idle"
  | "connecting"
  | "connected"
  | "reconnecting"
  | "unauthenticated";

interface UiState {
  sidebarCollapsed: boolean;
  mobileNavOpen: boolean;
  commandPaletteOpen: boolean;
  shortcutsModalOpen: boolean;
  wsStatus: WebSocketConnectionStatus;
  workspaceWorkflows: Workflow[];

  toggleSidebar: () => void;
  setSidebarCollapsed: (collapsed: boolean) => void;
  setMobileNavOpen: (open: boolean) => void;
  setCommandPaletteOpen: (open: boolean) => void;
  setShortcutsModalOpen: (open: boolean) => void;
  setWsStatus: (status: WebSocketConnectionStatus) => void;
  setWorkspaceWorkflows: (workflows: Workflow[]) => void;
}

export const useUiStore = create<UiState>((set) => ({
  sidebarCollapsed: false,
  mobileNavOpen: false,
  commandPaletteOpen: false,
  shortcutsModalOpen: false,
  wsStatus: "idle",
  workspaceWorkflows: [],

  toggleSidebar: () =>
    set((state) => {
      const next = !state.sidebarCollapsed;
      if (typeof window !== "undefined") {
        try {
          localStorage.setItem("orynx_sidebar_collapsed", String(next));
        } catch {
          // Ignore storage quota errors
        }
      }
      return { sidebarCollapsed: next };
    }),
  setSidebarCollapsed: (collapsed) => {
    if (typeof window !== "undefined") {
      try {
        localStorage.setItem("orynx_sidebar_collapsed", String(collapsed));
      } catch {
        // Ignore storage quota errors
      }
    }
    set({ sidebarCollapsed: collapsed });
  },
  setMobileNavOpen: (open) => set({ mobileNavOpen: open }),
  setCommandPaletteOpen: (open) => set({ commandPaletteOpen: open }),
  setShortcutsModalOpen: (open) => set({ shortcutsModalOpen: open }),
  setWsStatus: (status) => set({ wsStatus: status }),
  setWorkspaceWorkflows: (workflows) => set({ workspaceWorkflows: workflows }),
}));
