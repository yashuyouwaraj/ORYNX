import type { CreateFormTriggerFieldDraft } from "../forms/helpers";
import { buildWebhookIngressPath } from "../webhooks/helpers.ts";
import type { WorkflowTriggerMode } from "./types";
import type {
  CreateSchedulePayload,
  MissedFirePolicy,
  ScheduleConcurrencyPolicy,
  ScheduleVersionPolicy,
  UpdateSchedulePayload,
  WorkflowSchedule,
} from "../../types/workflow";
import type {
  WorkflowTriggersResponse,
  WorkflowTriggerSummary,
} from "../../types/trigger";

export interface ScheduleTriggerFormState {
  workflowId: string;
  name: string;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  versionPolicy: ScheduleVersionPolicy;
  pinnedVersionInput: string;
  missedFirePolicy: MissedFirePolicy;
  concurrencyPolicy: ScheduleConcurrencyPolicy;
}

export type ScheduleTriggerField = "name" | "cronExpression" | "timezone" | "pinnedVersion";
export type ScheduleTriggerFieldErrors = Partial<Record<ScheduleTriggerField, string>>;

export type ScheduleTriggerValidationResult =
  | { ok: true; payload: CreateSchedulePayload }
  | { ok: false; error: string };

export type ScheduleTriggerFieldsValidationResult =
  | { ok: true; payload: CreateSchedulePayload }
  | { ok: false; error: string; fieldErrors: ScheduleTriggerFieldErrors };

export function createScheduleTriggerForm(
  workflowId: number,
  loadedVersion: number,
  timezone: string,
): ScheduleTriggerFormState {
  return {
    workflowId: String(workflowId),
    name: `Workflow ${workflowId} schedule`,
    cronExpression: "0 */5 * * * *",
    timezone: timezone || "UTC",
    enabled: false,
    versionPolicy: "CURRENT_VERSION_AT_FIRE_TIME",
    pinnedVersionInput: String(Math.max(1, loadedVersion)),
    missedFirePolicy: "SKIP",
    concurrencyPolicy: "FORBID_OVERLAPPING",
  };
}

export function scheduleToTriggerForm(
  schedule: WorkflowSchedule,
): ScheduleTriggerFormState {
  return {
    workflowId: String(schedule.workflowId),
    name: schedule.name,
    cronExpression: schedule.cronExpression,
    timezone: schedule.timezone,
    enabled: schedule.enabled,
    versionPolicy: schedule.versionPolicy,
    pinnedVersionInput: String(schedule.pinnedVersionNumber ?? 1),
    missedFirePolicy: schedule.missedFirePolicy,
    concurrencyPolicy: schedule.concurrencyPolicy,
  };
}

function isValidTimeZone(timezone: string): boolean {
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: timezone }).format();
    return true;
  } catch {
    return false;
  }
}

export function validateScheduleTriggerFields(
  input: ScheduleTriggerFormState,
): ScheduleTriggerFieldsValidationResult {
  const fieldErrors: ScheduleTriggerFieldErrors = {};
  let error: string | null = null;
  const addFieldError = (field: ScheduleTriggerField, message: string) => {
    fieldErrors[field] = message;
    if (error === null) error = message;
  };

  const workflowId = Number(input.workflowId);
  if (!Number.isInteger(workflowId) || workflowId <= 0) {
    error = "Save the workflow before configuring its schedule.";
  }

  const name = input.name.trim();
  if (!name || name.length > 255) {
    addFieldError("name", "Schedule name is required (max 255 characters).");
  }

  const cronExpression = input.cronExpression.trim();
  // Mirrors CronScheduleCalculator.normalizeAndValidateCron: whitespace is
  // collapsed and a 5-field expression is normalized by prepending "0 ", and
  // both the trimmed and the normalized form must stay within 128 characters.
  const collapsedCron = cronExpression.replace(/\s+/g, " ");
  const cronFieldCount = collapsedCron ? collapsedCron.split(" ").length : 0;
  const normalizedCronLength = cronFieldCount === 5 ? collapsedCron.length + 2 : collapsedCron.length;
  if (
    !cronExpression ||
    collapsedCron.length > 128 ||
    normalizedCronLength > 128 ||
    ![5, 6].includes(cronFieldCount)
  ) {
    addFieldError(
      "cronExpression",
      "Enter a 5-field Unix or 6-field Spring cron expression (max 128 characters).",
    );
  }

  const timezone = input.timezone.trim();
  if (!timezone || timezone.length > 64 || !isValidTimeZone(timezone)) {
    addFieldError("timezone", "Enter a valid IANA timezone, such as UTC or Asia/Kolkata.");
  }

  const pinnedVersionNumber =
    input.versionPolicy === "PINNED_VERSION" ? Number(input.pinnedVersionInput) : null;
  if (
    input.versionPolicy === "PINNED_VERSION" &&
    (!Number.isInteger(pinnedVersionNumber) || (pinnedVersionNumber ?? 0) < 1)
  ) {
    addFieldError("pinnedVersion", "Pinned workflow version must be a positive integer.");
  }

  if (error !== null) return { ok: false, error, fieldErrors };

  return {
    ok: true,
    payload: {
      workflowId,
      name,
      cronExpression,
      timezone,
      enabled: input.enabled,
      versionPolicy: input.versionPolicy,
      pinnedVersionNumber,
      missedFirePolicy: input.missedFirePolicy,
      concurrencyPolicy: input.concurrencyPolicy,
    },
  };
}

export function validateScheduleTriggerForm(
  input: ScheduleTriggerFormState,
): ScheduleTriggerValidationResult {
  const result = validateScheduleTriggerFields(input);
  return result.ok ? result : { ok: false, error: result.error };
}

export function toUpdateSchedulePayload(
  input: ScheduleTriggerFormState,
  expectedVersion: number,
): UpdateSchedulePayload | { error: string } {
  const result = validateScheduleTriggerForm(input);
  if (!result.ok) return { error: result.error };
  return {
    name: result.payload.name,
    cronExpression: result.payload.cronExpression,
    timezone: result.payload.timezone,
    versionPolicy: result.payload.versionPolicy ?? "CURRENT_VERSION_AT_FIRE_TIME",
    pinnedVersionNumber: result.payload.pinnedVersionNumber,
    missedFirePolicy: result.payload.missedFirePolicy ?? "SKIP",
    concurrencyPolicy: result.payload.concurrencyPolicy ?? "FORBID_OVERLAPPING",
    expectedVersion,
  };
}

export function isUpdateSchedulePayload(
  value: UpdateSchedulePayload | { error: string },
): value is UpdateSchedulePayload {
  return !("error" in value);
}

export function resolveInitialTriggerMode(
  triggers: WorkflowTriggersResponse | null,
): WorkflowTriggerMode {
  if (!triggers) return "MANUAL";
  if (triggers.schedules.content.some((item) => item.enabled && !item.paused)) return "SCHEDULE";
  if (triggers.webhooks.content.some((item) => item.enabled)) return "WEBHOOK";
  if (triggers.forms.content.some((item) => item.enabled)) return "FORM";
  if (triggers.schedules.content.length > 0) return "SCHEDULE";
  if (triggers.webhooks.content.length > 0) return "WEBHOOK";
  if (triggers.forms.content.length > 0) return "FORM";
  if (triggers.legacySchedule.scheduled) return "SCHEDULE";
  return "MANUAL";
}

export function summarizeWorkflowTriggers(
  triggers: WorkflowTriggersResponse | null,
): WorkflowTriggerSummary {
  const schedules = triggers?.schedules.content ?? [];
  const webhooks = triggers?.webhooks.content ?? [];
  const forms = triggers?.forms.content ?? [];
  const legacyCount = triggers?.legacySchedule.scheduled ? 1 : 0;
  const configuredCount =
    Math.max(triggers?.schedules.totalElements ?? 0, schedules.length) +
    Math.max(triggers?.webhooks.totalElements ?? 0, webhooks.length) +
    Math.max(triggers?.forms.totalElements ?? 0, forms.length) +
    legacyCount;
  const activeCount =
    schedules.filter((item) => item.enabled && !item.paused).length +
    webhooks.filter((item) => item.enabled).length +
    forms.filter((item) => item.enabled).length +
    legacyCount;
  const partiallyLoaded = Boolean(
    triggers &&
      [triggers.schedules, triggers.webhooks, triggers.forms].some(
        (page) => (page.totalElements ?? page.content.length) > page.content.length,
      ),
  );
  const mode = resolveInitialTriggerMode(triggers);
  return {
    mode,
    configuredCount,
    activeCount,
    partiallyLoaded,
    label:
      configuredCount === 0
        ? "Manual start"
        : `${configuredCount} saved trigger${configuredCount === 1 ? "" : "s"} · ${activeCount} active${partiallyLoaded ? " in loaded records" : ""}`,
  };
}

export function hasTriggerDraftChanges<T>(current: T, saved: T | null): boolean {
  return saved === null || JSON.stringify(current) !== JSON.stringify(saved);
}

/**
 * Keeps the user's selected trigger record across a refresh. The previously
 * selected record wins when it still exists; otherwise the first remaining
 * record is returned, and `null` when nothing is left (new-draft state).
 */
export function reconcileTriggerSelection<T extends { id: number }>(
  records: T[],
  selectedId: number | null,
): T | null {
  if (records.length === 0) return null;
  const current = selectedId === null ? null : records.find((item) => item.id === selectedId);
  return current ?? records[0];
}

export function buildWebhookEndpointUrl(triggerKey: string, apiBaseUrl: string): string {
  return `${apiBaseUrl.replace(/\/+$/, "")}${buildWebhookIngressPath(triggerKey)}`;
}

export function formatTriggerTime(epochMs?: number | null): string {
  if (!epochMs) return "Not available";
  const date = new Date(epochMs);
  return Number.isNaN(date.getTime()) ? "Not available" : date.toLocaleString();
}

export const DEFAULT_FORM_FIELD: CreateFormTriggerFieldDraft = {
  name: "email",
  label: "Work Email",
  type: "email",
  required: true,
  optionsText: "",
};
