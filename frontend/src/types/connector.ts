export type ConnectorProviderType =
  | "GITHUB"
  | "GMAIL"
  | "GOOGLE_SHEETS"
  | "GOOGLE_DRIVE"
  | "SLACK";

export type ConnectorAuthType =
  | "GITHUB_APP"
  | "OAUTH2"
  | "SIGNING_SECRET"
  | "BOT_TOKEN";

export type ConnectorConnectionStatus =
  | "ACTIVE"
  | "EXPIRED"
  | "REVOKED"
  | "ERROR";

export type ConnectorSubscriptionStatus =
  | "ACTIVE"
  | "PAUSED"
  | "DISABLED"
  | "ERROR";

export type ConnectorDeliveryStatus =
  | "ACCEPTED"
  | "CLAIMED"
  | "DISPATCHED"
  | "FAILED";

export interface ConnectorProviderDescriptor {
  provider: string;
  displayName: string;
  status: "SUPPORTED" | "COMPATIBLE_NOT_IMPLEMENTED";
  deliveryMode: "WEBHOOK" | "POLLING";
  authTypes: string[];
  supportedEvents: string[];
  notes: string;
}

export interface ConnectorConnection {
  id: number;
  userId: number;
  provider: ConnectorProviderType;
  displayName: string;
  externalAccountId: string;
  authType: ConnectorAuthType;
  scopes: string[];
  metadata: Record<string, unknown>;
  status: ConnectorConnectionStatus;
  tokenExpiresAt?: string | null;
  lastRefreshedAt?: string | null;
  lastError?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface CreateConnectorConnectionPayload {
  provider: ConnectorProviderType;
  displayName: string;
  externalAccountId: string;
  authType: ConnectorAuthType;
  scopes?: string[];
  credentials: Record<string, unknown>;
  metadata?: Record<string, unknown>;
}

export interface ConnectorSubscription {
  id: number;
  userId: number;
  connectionId: number;
  workflowId: number;
  provider: ConnectorProviderType;
  subscriptionKey: string;
  eventType: string;
  config: Record<string, unknown>;
  ingressPath?: string | null;
  pollIntervalSeconds: number;
  nextPollAt?: string | null;
  enabled: boolean;
  status: ConnectorSubscriptionStatus;
  lastError?: string | null;
  createdAt: string;
  updatedAt: string;
  /** Returned once on create or rotate-secret for webhook providers; always null otherwise. */
  signingSecret?: string | null;
}

export interface CreateConnectorSubscriptionPayload {
  connectionId: number;
  workflowId: number;
  eventType: string;
  config?: Record<string, unknown>;
  signingSecret?: string;
  pollIntervalSeconds?: number;
}

export interface UpdateConnectorSubscriptionPayload {
  workflowId?: number;
  eventType?: string;
  config?: Record<string, unknown>;
  pollIntervalSeconds?: number;
}

export interface ConnectorTestEventResult {
  valid: boolean;
  provider: ConnectorProviderType;
  eventType: string;
  normalizedPayload: Record<string, unknown>;
  issues: string[];
}

export interface ConnectorDelivery {
  id: number;
  subscriptionId: number;
  provider: ConnectorProviderType;
  eventType: string;
  externalEventId: string;
  status: ConnectorDeliveryStatus;
  executionId?: number | null;
  attemptCount: number;
  maxAttempts: number;
  nextAttemptAt: string;
  failureReason?: string | null;
  receivedAt: string;
  dispatchedAt?: string | null;
}
