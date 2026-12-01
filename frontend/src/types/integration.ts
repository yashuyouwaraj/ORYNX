import type { DesignerTaskType } from "@/lib/designer/types";

export type IntegrationCategory =
  | "API & HTTP"
  | "Webhooks"
  | "Security & Credentials"
  | "Developer Tools"
  | "Messaging"
  | "Data & Storage"
  | "Cloud & Infrastructure"
  | "Monitoring & Observability";

export type IntegrationAvailability =
  | "Available"
  | "Configurable"
  | "Supported via HTTP"
  | "Planned"
  | "Not implemented";

export interface IntegrationCapability {
  id: string;
  name: string;
  category: IntegrationCategory;
  description: string;
  capabilityType: string;
  availability: IntegrationAvailability;
  configMethod: string;
  authRequirement: string;
  taskType?: DesignerTaskType;
  supportedFeatures: string[];
  securityNotes: string[];
  limitations: string[];
  exampleConfig?: {
    title: string;
    payload: Record<string, unknown>;
  };
  primaryAction?: {
    label: string;
    href: string;
  };
}

export interface InternalInfrastructureNote {
  component: string;
  role: string;
  externalIntegration: false;
}
