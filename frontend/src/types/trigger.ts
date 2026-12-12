import type { FormTrigger } from "@/types/form";
import type { WebhookTrigger } from "@/types/webhook";
import type { WorkflowSchedule } from "@/types/workflow";

export interface TriggerPage<T> {
  content: T[];
  number?: number;
  size?: number;
  totalElements?: number;
  totalPages?: number;
  first?: boolean;
  last?: boolean;
}

/** Read-only aggregation returned by the workflow trigger facade. */
export interface WorkflowTriggersResponse {
  workflowId: number;
  currentVersion: number;
  schedules: TriggerPage<WorkflowSchedule>;
  webhooks: TriggerPage<WebhookTrigger>;
  forms: TriggerPage<FormTrigger>;
  legacySchedule: {
    scheduled: boolean;
    scheduledAt: string | null;
  };
}

export type ConfigurableTriggerType = "SCHEDULE" | "WEBHOOK" | "FORM";

export interface WorkflowTriggerSummary {
  mode: "MANUAL" | ConfigurableTriggerType;
  configuredCount: number;
  activeCount: number;
  partiallyLoaded: boolean;
  label: string;
}
