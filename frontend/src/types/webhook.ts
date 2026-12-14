export type WebhookDeliveryStatus =
  | "ACCEPTED"
  | "DISPATCHED"
  | "DUPLICATE"
  | "FAILED"
  | "REJECTED";

export interface WebhookTrigger {
  id: number;
  userId: number;
  workflowId: number;
  triggerKey: string;
  name: string;
  eventType: string;
  enabled: boolean;
  replayWindowSeconds: number;
  createdAt: number;
  updatedAt: number;
  /**
   * Populated only once in the 201 Created response; always null on subsequent reads.
   */
  signingSecret?: string | null;
}

export interface CreateWebhookTriggerPayload {
  workflowId: number;
  triggerKey: string;
  name: string;
  eventType: string;
  signingSecret?: string;
  replayWindowSeconds?: number;
}

export interface UpdateWebhookTriggerPayload {
  name?: string;
  eventType?: string;
  replayWindowSeconds?: number;
}

export interface WebhookDelivery {
  id: number;
  triggerId: number;
  deliveryId: string;
  eventType: string;
  requestTimestamp: number;
  status: WebhookDeliveryStatus;
  executionId?: number | null;
  failureReason?: string | null;
  receivedAt: number;
}

export interface WebhookTriggerTestRequest {
  payload: string;
  timestamp?: string;
  deliveryId?: string;
  eventType?: string;
  signature?: string;
}

export interface WebhookTriggerTestIssue {
  stage: string;
  message: string;
}

export interface WebhookTriggerTestResponse {
  triggerId: number;
  triggerKey: string;
  triggerEnabled: boolean;
  valid: boolean;
  signatureMode: string;
  resolved: { eventType: string; deliveryId: string | null; timestamp: number | null };
  issues: WebhookTriggerTestIssue[];
}
