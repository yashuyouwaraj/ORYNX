import type {
  DesignerDraft,
  DesignerTaskType,
} from "@/lib/designer/types";

export type TemplateCategory =
  | "API & Integration"
  | "Data Processing"
  | "DevOps & Infrastructure"
  | "Monitoring"
  | "Automation";

export type TemplateDifficulty = "Beginner" | "Intermediate" | "Advanced";

export type TemplateSortKey =
  | "name_asc"
  | "tasks_asc"
  | "tasks_desc"
  | "complexity";

export interface TemplateTaskSummary {
  taskKey: string;
  name: string;
  taskType: DesignerTaskType;
  dependsOn: string[];
  description: string;
}

export interface WorkflowTemplate {
  id: string;
  name: string;
  description: string;
  category: TemplateCategory;
  tags: string[];
  difficulty: TemplateDifficulty;
  complexityLabel: string;
  requiredSecrets: string[];
  supportsSchedule: boolean;
  limitations: string[];
  taskSummaries: TemplateTaskSummary[];
  draft: DesignerDraft;
}

export interface TemplateCustomizationInput {
  name: string;
  goal: string;
  primaryUrlOverride?: string;
  timeoutOverrideMs?: string;
  scheduledAt?: string;
}
