import type { CreateWebhookTriggerPayload } from "../../types/webhook";

const TRIGGER_KEY_REGEX = /^[a-z0-9][a-z0-9._-]{2,63}$/;
const EVENT_TYPE_REGEX = /^[A-Za-z0-9._-]{2,64}$/;

export interface CreateWebhookTriggerFormInput {
  workflowId: string;
  triggerKey: string;
  name: string;
  eventType: string;
  signingSecret?: string;
  replayWindowSeconds?: string;
}

export type CreateWebhookTriggerValidationResult =
  | { ok: true; payload: CreateWebhookTriggerPayload }
  | { ok: false; error: string };

export function validateCreateWebhookTriggerForm(
  input: CreateWebhookTriggerFormInput,
): CreateWebhookTriggerValidationResult {
  const workflowId = Number(input.workflowId);
  if (!Number.isInteger(workflowId) || workflowId <= 0) {
    return { ok: false, error: "Select a valid target workflow." };
  }

  const triggerKey = input.triggerKey.trim().toLowerCase();
  if (!TRIGGER_KEY_REGEX.test(triggerKey)) {
    return {
      ok: false,
      error:
        "Trigger key must be 3-64 lowercase characters (^[a-z0-9][a-z0-9._-]{2,63}$).",
    };
  }

  const name = input.name.trim();
  if (!name || name.length > 120) {
    return { ok: false, error: "Name is required (max 120 characters)." };
  }

  const eventType = input.eventType.trim();
  if (!EVENT_TYPE_REGEX.test(eventType)) {
    return {
      ok: false,
      error: "Event type must be 2-64 characters matching ^[A-Za-z0-9._-]{2,64}$.",
    };
  }

  const rawSecret = input.signingSecret?.trim() ?? "";
  if (rawSecret.length > 0 && rawSecret.length < 16) {
    return {
      ok: false,
      error:
        "Custom signing secret must be at least 16 characters (or leave blank to auto-generate).",
    };
  }

  let replayWindowSeconds: number | undefined;
  const rawWindow = input.replayWindowSeconds?.trim() ?? "";
  if (rawWindow !== "") {
    const num = Number(rawWindow);
    if (!Number.isInteger(num) || num < 30 || num > 3600) {
      return {
        ok: false,
        error: "Replay window must be an integer between 30 and 3600 seconds.",
      };
    }
    replayWindowSeconds = num;
  }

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

export function buildWebhookIngressPath(triggerKey: string): string {
  return `/api/v1/webhooks/ingest/${encodeURIComponent(triggerKey)}`;
}
