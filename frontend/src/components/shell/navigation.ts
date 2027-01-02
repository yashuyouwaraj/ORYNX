export type NavSectionId = "core" | "build" | "observe" | "admin";

export interface NavItem {
  id: string;
  label: string;
  href: string;
  shortcut?: string;
  description: string;
  adminOnly?: boolean;
}

export interface NavSection {
  id: NavSectionId;
  label: string;
  items: NavItem[];
}

export const PRIMARY_NAV_ITEMS: NavItem[] = [
  {
    id: "workspace",
    label: "Workspace",
    href: "/workspace",
    shortcut: "G W",
    description: "Workflow execution, DAG topology, and live timeline",
  },
  {
    id: "workflows",
    label: "Workflows",
    href: "/workflows",
    shortcut: "G F",
    description: "Manage workflow definitions, lifecycle actions, and duplication",
  },
  {
    id: "schedules",
    label: "Schedules",
    href: "/schedules",
    shortcut: "G S",
    description: "Manage scheduled workflow executions and upcoming triggers",
  },
  {
    id: "approvals",
    label: "Approvals",
    href: "/approvals",
    shortcut: "G H",
    description: "Human-in-the-loop approvals, signals, and resume dispatch",
  },
  {
    id: "webhooks",
    label: "Webhooks",
    href: "/webhooks",
    shortcut: "G K",
    description: "Inbound HMAC webhook triggers and delivery audit history",
  },
  {
    id: "forms",
    label: "Forms",
    href: "/forms",
    shortcut: "G U",
    description: "Public form triggers, field schemas, and submission audit history",
  },
  {
    id: "workers",
    label: "Workers",
    href: "/workers",
    shortcut: "G R",
    description: "Platform service health, active workload, and capacity overview",
  },
  {
    id: "designer",
    label: "Designer",
    href: "/designer",
    shortcut: "G D",
    description: "Visual workflow DAG authoring, validation, and task config",
  },
  {
    id: "templates",
    label: "Templates",
    href: "/templates",
    shortcut: "G L",
    description: "Curated workflow blueprints and instant DAG instantiation",
  },
  {
    id: "integrations",
    label: "Integrations",
    href: "/integrations",
    shortcut: "G I",
    description: "HTTP_CALL capabilities, outbound webhooks, and connector roadmap",
  },
  {
    id: "capabilities",
    label: "Capabilities",
    href: "/capabilities",
    shortcut: "G C",
    description: "Registered platform capabilities, schemas, and versions",
  },
  {
    id: "agents",
    label: "Agents",
    href: "/agents",
    shortcut: "G E",
    description: "Tenant-scoped agent identities, roles, and capability allowlists",
  },
  {
    id: "memory",
    label: "Memory",
    href: "/memory",
    shortcut: "G M",
    description: "Shared organizational memory explorer across ORG, WORKFLOW, AGENT, and EXECUTION scopes",
  },
  {
    id: "artifacts",
    label: "Artifacts",
    href: "/artifacts",
    shortcut: "G V",
    description: "Tenant-scoped mission outputs, checksums, and sandbox runtime status",
  },
  {
    id: "marketplace",
    label: "Marketplace",
    href: "/marketplace",
    shortcut: "G B",
    description: "Plugin catalog, trust tiers, and Capability -> Skill -> Tool -> Runtime chains",
  },
  {
    id: "intelligence",
    label: "Intelligence",
    href: "/intelligence",
    shortcut: "G J",
    description: "World Intelligence globe and public feed provenance",
  },
  {
    id: "observability",
    label: "Observability",
    href: "/observability",
    shortcut: "G O",
    description: "Telemetry overview, trace correlation, and Grafana links",
  },
  {
    id: "analytics",
    label: "Analytics",
    href: "/analytics",
    shortcut: "G A",
    description: "Execution reliability, duration performance, and trends",
  },
  {
    id: "organization",
    label: "Organization",
    href: "/organization",
    shortcut: "G T",
    description: "Tenant context, identity governance, and scoped secrets",
    adminOnly: true,
  },
  {
    id: "permissions",
    label: "Permissions",
    href: "/permissions",
    shortcut: "G P",
    description: "RBAC roles, endpoint enforcement boundaries, and access audit",
    adminOnly: true,
  },
  {
    id: "admin",
    label: "Admin Console",
    href: "/admin",
    shortcut: "G X",
    description: "Platform users, roles, signing keys, and audit logs",
    adminOnly: true,
  },
];

const NAV_BY_ID = new Map(PRIMARY_NAV_ITEMS.map((item) => [item.id, item]));

function pickNavItems(ids: string[]): NavItem[] {
  return ids
    .map((id) => NAV_BY_ID.get(id))
    .filter((item): item is NavItem => Boolean(item));
}

export const NAV_SECTIONS: NavSection[] = [
  {
    id: "core",
    label: "Core",
    items: pickNavItems(["workspace", "workflows", "schedules", "approvals"]),
  },
  {
    id: "build",
    label: "Build",
    items: pickNavItems([
      "designer",
      "templates",
      "webhooks",
      "forms",
      "integrations",
      "capabilities",
      "agents",
      "memory",
      "artifacts",
      "marketplace",
    ]),
  },
  {
    id: "observe",
    label: "Observe",
    items: pickNavItems(["observability", "analytics", "workers", "intelligence"]),
  },
  {
    id: "admin",
    label: "Admin",
    items: pickNavItems(["organization", "permissions", "admin"]),
  },
];

export function resolveRouteContext(pathname: string): {
  title: string;
  section: string;
} {
  if (pathname === "/admin" || pathname.startsWith("/admin/")) {
    return {
      title: "Admin Console",
      section: "Administration",
    };
  }
  if (pathname === "/analytics" || pathname.startsWith("/analytics/")) {
    return {
      title: "Workflow Analytics",
      section: "Telemetry",
    };
  }
  if (pathname === "/integrations" || pathname.startsWith("/integrations/")) {
    return {
      title: "Integrations",
      section: "Connectivity",
    };
  }
  if (pathname === "/capabilities" || pathname.startsWith("/capabilities/")) {
    return {
      title: "Capability Registry",
      section: "Registry",
    };
  }
  if (pathname === "/agents" || pathname.startsWith("/agents/")) {
    return {
      title: "Agent Registry",
      section: "Multi-Agent",
    };
  }
  if (pathname === "/memory" || pathname.startsWith("/memory/")) {
    return {
      title: "Memory Explorer",
      section: "Multi-Agent",
    };
  }
  if (pathname === "/artifacts" || pathname.startsWith("/artifacts/")) {
    return {
      title: "Artifacts & Runtimes",
      section: "Execution",
    };
  }
  if (pathname === "/marketplace" || pathname.startsWith("/marketplace/")) {
    return {
      title: "Plugin Marketplace",
      section: "Registry",
    };
  }
  if (pathname === "/intelligence" || pathname.startsWith("/intelligence/")) {
    return {
      title: "World Intelligence",
      section: "Telemetry",
    };
  }
  if (pathname === "/approvals" || pathname.startsWith("/approvals/")) {
    return {
      title: "Approvals & Signals",
      section: "Human-in-the-Loop",
    };
  }
  if (pathname === "/webhooks" || pathname.startsWith("/webhooks/")) {
    return {
      title: "Webhook Triggers",
      section: "Connectivity",
    };
  }
  if (pathname === "/forms" || pathname.startsWith("/forms/")) {
    return {
      title: "Form Triggers",
      section: "Connectivity",
    };
  }
  if (pathname === "/templates" || pathname.startsWith("/templates/")) {
    return {
      title: "Workflow Templates",
      section: "Authoring",
    };
  }
  if (pathname === "/permissions" || pathname.startsWith("/permissions/")) {
    return {
      title: "RBAC & Permissions",
      section: "Governance",
    };
  }
  if (pathname === "/organization" || pathname.startsWith("/organization/")) {
    return {
      title: "Tenant & Organization",
      section: "Governance",
    };
  }
  if (pathname === "/workers" || pathname.startsWith("/workers/")) {
    return {
      title: "Resources & Workers",
      section: "Infrastructure",
    };
  }
  if (pathname === "/schedules") {
    return {
      title: "Schedules",
      section: "Automation",
    };
  }
  if (pathname.startsWith("/schedules/")) {
    const id = pathname.replace("/schedules/", "").split("/")[0];
    return {
      title: id ? `Schedule #${id}` : "Schedule Detail",
      section: "Automation",
    };
  }
  if (pathname === "/workflows") {
    return {
      title: "Workflows",
      section: "Management",
    };
  }
  if (pathname.startsWith("/workflows/")) {
    const id = pathname.replace("/workflows/", "").split("/")[0];
    return {
      title: id ? `Workflow #${id}` : "Workflow Detail",
      section: "Executions",
    };
  }
  if (pathname.startsWith("/designer")) {
    return {
      title: "Workflow Designer",
      section: "Authoring",
    };
  }
  if (pathname.startsWith("/login")) {
    return {
      title: "Sign In",
      section: "Authentication",
    };
  }
  if (pathname.startsWith("/register")) {
    return {
      title: "Create Account",
      section: "Authentication",
    };
  }
  if (pathname.startsWith("/observability")) {
    return {
      title: "Observability & Traces",
      section: "Telemetry",
    };
  }
  if (pathname === "/workspace" || pathname.startsWith("/workspace/")) {
    return {
      title: "Control Plane",
      section: "Workspace",
    };
  }
  return {
    title: "Control Plane",
    section: "Workspace",
  };
}
