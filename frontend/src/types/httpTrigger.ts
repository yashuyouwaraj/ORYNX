export type HttpTriggerMethod = "GET" | "POST" | "PUT" | "PATCH";
export type HttpTriggerAuthMode = "JWT" | "API_KEY";

export interface HttpSyncTrigger {
  id: number;
  userId: number;
  workflowId: number;
  triggerKey: string;
  name: string;
  httpMethod: HttpTriggerMethod;
  authMode: HttpTriggerAuthMode;
  responseStatus: number;
  responseTimeoutMs: number;
  maxConcurrent: number;
  responseHeaders: Record<string, string>;
  responseFieldPath?: string | null;
  requiredFields: string[];
  enabled: boolean;
  invokePath: string;
  createdAt: number;
  updatedAt: number;
  /** Returned only once on create or key rotation; null on reads. */
  apiKey?: string | null;
}

export interface CreateHttpSyncTriggerPayload {
  workflowId: number;
  triggerKey: string;
  name: string;
  httpMethod?: HttpTriggerMethod;
  authMode?: HttpTriggerAuthMode;
  apiKey?: string;
  responseStatus?: number;
  responseTimeoutMs?: number;
  maxConcurrent?: number;
  responseHeaders?: Record<string, string>;
  responseFieldPath?: string;
  requiredFields?: string[];
}

export interface UpdateHttpSyncTriggerPayload {
  name?: string;
  httpMethod?: HttpTriggerMethod;
  authMode?: HttpTriggerAuthMode;
  responseStatus?: number;
  responseTimeoutMs?: number;
  maxConcurrent?: number;
  responseHeaders?: Record<string, string>;
  responseFieldPath?: string;
  requiredFields?: string[];
}
