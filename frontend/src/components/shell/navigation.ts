export interface NavItem {
  id: string;
  label: string;
  href: string;
  shortcut?: string;
  description: string;
}

export const PRIMARY_NAV_ITEMS: NavItem[] = [
  {
    id: "workspace",
    label: "Workspace",
    href: "/",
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
    id: "designer",
    label: "Designer",
    href: "/designer",
    shortcut: "G D",
    description: "Visual workflow DAG authoring, validation, and task config",
  },
  {
    id: "observability",
    label: "Observability",
    href: "/observability",
    shortcut: "G O",
    description: "Telemetry overview, trace correlation, and Grafana links",
  },
];

export function resolveRouteContext(pathname: string): {
  title: string;
  section: string;
} {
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
  if (pathname.startsWith("/observability")) {
    return {
      title: "Observability & Traces",
      section: "Telemetry",
    };
  }
  return {
    title: "Control Plane",
    section: "Workspace",
  };
}
