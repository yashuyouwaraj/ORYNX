import type { CreateWebhookTriggerPayload } from "../../types/webhook";

// Mirrors the orchestrator's authoritative validation:
// WebhookSecurityValidator.TRIGGER_KEY_PATTERN / EVENT_TYPE_PATTERN and
// MIN_SECRET_LENGTH / MAX_SECRET_LENGTH.
const TRIGGER_KEY_REGEX = /^[a-z0-9][a-z0-9_-]{2,63}$/;
const EVENT_TYPE_REGEX = /^[a-z0-9][a-z0-9._-]{1,63}$/;
const MIN_SECRET_LENGTH = 16;
const MAX_SECRET_LENGTH = 256;
// Mirrors WebhookSecurityValidator.validateProvidedSecret, which rejects any
// character <= 0x20 and 0x7F.
const SECRET_CONTROL_CHARACTERS = /[\u0000-\u0020\u007F]/;

export interface CreateWebhookTriggerFormInput {
  workflowId: string;
  triggerKey: string;
  name: string;
  eventType: string;
  signingSecret?: string;
  replayWindowSeconds?: string;
}

export type CreateWebhookTriggerField =
  | "triggerKey"
  | "name"
  | "eventType"
  | "signingSecret"
  | "replayWindowSeconds";
export type CreateWebhookTriggerFieldErrors = Partial<Record<CreateWebhookTriggerField, string>>;

export type CreateWebhookTriggerValidationResult =
  | { ok: true; payload: CreateWebhookTriggerPayload }
  | { ok: false; error: string };

export type CreateWebhookTriggerFieldsValidationResult =
  | { ok: true; payload: CreateWebhookTriggerPayload }
  | { ok: false; error: string; fieldErrors: CreateWebhookTriggerFieldErrors };

export function validateCreateWebhookTriggerFields(
  input: CreateWebhookTriggerFormInput,
): CreateWebhookTriggerFieldsValidationResult {
  const fieldErrors: CreateWebhookTriggerFieldErrors = {};
  let error: string | null = null;
  const addFieldError = (field: CreateWebhookTriggerField, message: string) => {
    fieldErrors[field] = message;
    if (error === null) error = message;
  };

  const workflowId = Number(input.workflowId);
  if (!Number.isInteger(workflowId) || workflowId <= 0) {
    error = "Select a valid target workflow.";
  }

  const triggerKey = input.triggerKey.trim().toLowerCase();
  if (!TRIGGER_KEY_REGEX.test(triggerKey)) {
    addFieldError(
      "triggerKey",
      "Trigger key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
    );
  }

  const name = input.name.trim();
  if (!name || name.length > 120) {
    addFieldError("name", "Name is required (max 120 characters).");
  }

  const eventType = input.eventType.trim().toLowerCase();
  if (!EVENT_TYPE_REGEX.test(eventType)) {
    addFieldError(
      "eventType",
      "Event type must be 2-64 characters matching ^[a-z0-9][a-z0-9._-]{1,63}$.",
    );
  }

  const rawSecret = input.signingSecret?.trim() ?? "";
  if (
    rawSecret.length > 0 &&
    (rawSecret.length < MIN_SECRET_LENGTH || rawSecret.length > MAX_SECRET_LENGTH)
  ) {
    addFieldError(
      "signingSecret",
      `Custom signing secret must be between ${MIN_SECRET_LENGTH} and ${MAX_SECRET_LENGTH} characters (or leave blank to auto-generate).`,
    );
  } else if (rawSecret.length > 0 && SECRET_CONTROL_CHARACTERS.test(rawSecret)) {
    addFieldError(
      "signingSecret",
      "Custom signing secret must not contain whitespace or control characters.",
    );
  }

  let replayWindowSeconds: number | undefined;
  const rawWindow = input.replayWindowSeconds?.trim() ?? "";
  if (rawWindow !== "") {
    const num = Number(rawWindow);
    if (!Number.isInteger(num) || num < 30 || num > 3600) {
      addFieldError(
        "replayWindowSeconds",
        "Replay window must be an integer between 30 and 3600 seconds.",
      );
    } else {
      replayWindowSeconds = num;
    }
  }

  if (error !== null) return { ok: false, error, fieldErrors };

  return {
    ok: true,
    payload: {
      workflowId,
      triggerKey,
      name,
      eventType,
      ...(rawSecret ? { signingSecret: rawSecret } : {}),
      ...(replayWindowSeconds !== undefined ? { replayWindowSeconds } : {}),
    },
  };
}

export function validateCreateWebhookTriggerForm(
  input: CreateWebhookTriggerFormInput,
): CreateWebhookTriggerValidationResult {
  const result = validateCreateWebhookTriggerFields(input);
  return result.ok ? result : { ok: false, error: result.error };
}

export function buildWebhookIngressPath(triggerKey: string): string {
  return `/api/v1/webhooks/ingest/${encodeURIComponent(triggerKey)}`;
}
