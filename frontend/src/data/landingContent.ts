export interface LandingFeatureTile {
  id: string;
  title: string;
  description: string;
  iconSrc: string;
  iconAlt: string;
}

export const LANDING_ASSETS = {
  background: "/assets/orynx-navy-amber-background.png",
  logo: "/assets/orynx-logo-transparent.png",
  dashboard: "/assets/ORYNX%20Workflow%20Designer%20Dashboard.png",
} as const;

export const LANDING_CTAS = {
  getStartedHref: "/register",
  learnMoreHref: "#features",
  loginHref: "/login",
  registerHref: "/register",
  workspaceHref: "/workspace",
} as const;

export const LANDING_FEATURES: LandingFeatureTile[] = [
  {
    id: "build-workflows",
    title: "Build Workflows",
    description: "Visual DAG authoring with conditional branching",
    iconSrc: "/assets/02-workflow-branching.png",
    iconAlt: "Workflow branching icon",
  },
  {
    id: "schedule-runs",
    title: "Schedule Runs",
    description: "Timezone-aware cron and one-shot execution",
    iconSrc: "/assets/03-scheduling-calendar.png",
    iconAlt: "Scheduling calendar icon",
  },
  {
    id: "human-approvals",
    title: "Human Approvals",
    description: "Pause runs for operator review and decisions",
    iconSrc: "/assets/04-human-approval.png",
    iconAlt: "Human approval icon",
  },
  {
    id: "monitor-operate",
    title: "Monitor & Operate",
    description: "Live execution timelines and trace correlation",
    iconSrc: "/assets/05-observability-dashboard.png",
    iconAlt: "Observability dashboard icon",
  },
];
