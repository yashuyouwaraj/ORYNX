import type {
  CreateSchedulePayload,
  DashboardSummary,
  NextFirePreview,
  PlatformHealth,
  ScheduleExecution,
  ScheduleLifecycleAction,
  UpdateSchedulePayload,
  Workflow,
  WorkflowExecution,
  WorkflowExecutionAnalytics,
  WorkflowLifecycleAction,
  WorkflowSchedule,
} from "@/types/workflow";
import type { WorkflowTaskNode } from "@/types/graph";
import type {
  TimelineCursorPage,
  TimelineQueryFilters,
} from "@/types/timeline";
import type {
  ObservabilityOverview,
  TraceCorrelationResponse,
} from "@/types/observability";
import type {
  GlobalWorkflowAnalytics,
  WorkflowHealthItem,
  WorkflowPerformanceItem,
} from "@/types/analytics";
import type {
  HumanWait,
  HumanWaitListQuery,
  RespondHumanWaitPayload,
} from "@/types/hitl";
import type {
  CreateWebhookTriggerPayload,
  UpdateWebhookTriggerPayload,
  WebhookDelivery,
  WebhookDeliveryStatus,
  WebhookTrigger,
  WebhookTriggerTestRequest,
  WebhookTriggerTestResponse,
} from "@/types/webhook";
import type {
  CreateFormTriggerPayload,
  FormSubmission,
  FormSubmitResponse,
  FormTrigger,
  FormTriggerTestResponse,
  PublicFormMetadata,
  UpdateFormTriggerPayload,
} from "@/types/form";
import type {
  Agent,
  AgentListQuery,
  AgentMessage,
  CreateAgentPayload,
  UpdateAgentPayload,
} from "@/types/agent";
import type {
  MemoryEntry,
  MemoryListQuery,
  MemoryScope,
  UpsertMemoryPayload,
} from "@/types/memory";
import type {
  ApiEnvelope,
  AuthRoleAudit,
  CreateSecretInput,
  RoleUpdateInput,
  SecretMetadata,
  SigningKeyMetadata,
  TokenRevocationResult,
} from "@/types/organization";
import type {
  Capability,
  CapabilityListQuery,
  DeprecateCapabilityPayload,
  RegisterCapabilityPayload,
} from "@/types/capability";
import type { CreateWorkflowPayload } from "@/lib/designer/types";
import type {
  ConnectorConnection,
  ConnectorDelivery,
  ConnectorProviderDescriptor,
  ConnectorProviderType,
  ConnectorSubscription,
  ConnectorTestEventResult,
  CreateConnectorConnectionPayload,
  CreateConnectorSubscriptionPayload,
  UpdateConnectorSubscriptionPayload,
} from "@/types/connector";
import type { WorkflowTriggersResponse } from "@/types/trigger";
import { clearStoredAuthToken } from "@/lib/auth/session";
import {
  createSafeApiErrorContext,
  generateTraceContext,
  type FrontendTraceContext,
} from "@/services/observability";

export type PageEnvelope<T> = {
  content: T[];
  number?: number;
  size?: number;
  totalElements?: number;
  totalPages?: number;
  first?: boolean;
  last?: boolean;
  [key: string]: unknown;
};

export const DEFAULT_PAGE_SIZE = 20;

const unwrapPageEnvelope = <T>(
  data: T[] | PageEnvelope<T>,
  page: number,
  size: number
): PageEnvelope<T> => {
  if (Array.isArray(data)) {
    return {
      content: data,
      number: page,
      size,
      totalElements: data.length,
      totalPages: data.length === 0 ? 0 : 1,
      first: page === 0,
      last: true,
    };
  }
  if (data && Array.isArray((data as PageEnvelope<T>).content)) {
    return data as PageEnvelope<T>;
  }
  return {
    content: [],
    number: page,
    size,
    totalElements: 0,
    totalPages: 0,
    first: true,
    last: true,
  };
};

export const API_BASE_URL =
  process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080";

const createHeaders = (
  token?: string,
  traceCtx?: FrontendTraceContext,
): HeadersInit => {
  const ctx = traceCtx ?? generateTraceContext();
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    traceparent: ctx.traceparent,
    "X-Request-ID": ctx.correlationId,
    "X-Correlation-ID": ctx.correlationId,
  };
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  return headers;
};

const extractSafeServerError = async (res: Response): Promise<string | null> => {
  if (res.status < 400 || res.status >= 500) return null;
  try {
    const payload = (await res.clone().json()) as {
      error?: unknown;
      message?: unknown;
    };
    const candidate =
      typeof payload?.error === "string" && payload.error.trim() !== ""
        ? payload.error
        : typeof payload?.message === "string" && payload.message.trim() !== ""
          ? payload.message
          : null;
    if (candidate) {
      return candidate.trim().slice(0, 200);
    }
  } catch {
    // Non-JSON or unreadable body
  }
  return null;
};

const fetchWithCorrelation = async (
  url: string,
  token?: string,
  errorLabel = "Request failed",
): Promise<Response> => {
  const traceCtx = generateTraceContext();
  const response = await fetch(url, {
    headers: createHeaders(token, traceCtx),
  });
  if (!response.ok) {
    if (response.status === 401 && token) {
      clearStoredAuthToken();
    }
    const safeCtx = createSafeApiErrorContext(url, response.status, traceCtx);
    const serverMsg = await extractSafeServerError(response);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `${errorLabel} (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as Error & { status?: number };
    err.status = safeCtx.status;
    throw err;
  }
  return response;
};

export const getWorkflowsPage = async (
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
  sort?: string,
): Promise<PageEnvelope<Workflow>> => {
  const sortParam = sort ? `&sort=${encodeURIComponent(sort)}` : "";
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows?page=${page}&size=${size}${sortParam}`,
    token,
    "Failed to fetch workflows",
  );

  const data = (await response.json()) as Workflow[] | PageEnvelope<Workflow>;
  return unwrapPageEnvelope(data, page, size);
};

export const getWorkflows = async (
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE
): Promise<Workflow[]> => {
  const pageData = await getWorkflowsPage(token, page, size);
  return pageData.content;
};

export const getWorkflowsByStatusPage = async (
  status: string,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<Workflow>> => {
  const cleanedStatus = encodeURIComponent(status.trim().toUpperCase());
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/status/${cleanedStatus}?page=${page}&size=${size}`,
    token,
    "Failed to fetch workflows by status",
  );

  const data = (await response.json()) as Workflow[] | PageEnvelope<Workflow>;
  return unwrapPageEnvelope(data, page, size);
};

export const getDashboardSummary = async (
  token?: string,
): Promise<DashboardSummary> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/dashboard/summary`,
    token,
    "Failed to fetch dashboard summary",
  );
  return response.json();
};

export const getPlatformHealth = async (
  token?: string,
): Promise<PlatformHealth> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/platform/health`,
    token,
    "Failed to fetch platform health",
  );
  return response.json();
};

export const getWorkflowTasksPage = async (
  workflowId: number,
  token?: string,
  page = 0,
  size = 100
): Promise<PageEnvelope<WorkflowTaskNode>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/tasks?page=${page}&size=${size}`,
    token,
    "Failed to fetch workflow tasks",
  );

  const data = (await response.json()) as
    | WorkflowTaskNode[]
    | PageEnvelope<WorkflowTaskNode>;
  return unwrapPageEnvelope(data, page, size);
};

export const getWorkflowTasks = async (
  workflowId: number,
  token?: string,
  page = 0,
  size = 100
): Promise<WorkflowTaskNode[]> => {
  const pageData = await getWorkflowTasksPage(workflowId, token, page, size);
  return pageData.content;
};

export const getAnalytics = async (
  token?: string,
): Promise<GlobalWorkflowAnalytics> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/analytics`,
    token,
    "Failed to fetch analytics",
  );

  return response.json();
};

// eslint-disable-next-line @typescript-eslint/no-explicit-any
export const getTimelinePage = async <T = any>(
  workflowId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE
): Promise<PageEnvelope<T>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/timeline/${workflowId}?page=${page}&size=${size}`,
    token,
    "Failed to fetch timeline",
  );

  const data = (await response.json()) as T[] | PageEnvelope<T>;
  return unwrapPageEnvelope(data, page, size);
};

export const getTimeline = async (
  workflowId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE
) => {
  const pageData = await getTimelinePage(workflowId, token, page, size);
  return pageData.content;
};

export const getTimelineEvents = async (
  workflowId: number,
  filters: TimelineQueryFilters = {},
  token?: string
): Promise<TimelineCursorPage> => {
  const params = new URLSearchParams();
  if (filters.taskId !== undefined) params.set("taskId", String(filters.taskId));
  if (filters.executionId !== undefined) params.set("executionId", String(filters.executionId));
  if (filters.eventType) params.set("eventType", filters.eventType);
  if (filters.category) params.set("category", filters.category);
  if (filters.outcome) params.set("outcome", filters.outcome);
  if (filters.cursorTs !== undefined) params.set("cursorTs", String(filters.cursorTs));
  if (filters.cursorId !== undefined) params.set("cursorId", String(filters.cursorId));
  params.set("size", String(filters.size ?? DEFAULT_PAGE_SIZE));

  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/timeline/${workflowId}/events?${params.toString()}`,
    token,
    "Failed to fetch workflow timeline events",
  );
  const data = (await response.json()) as Partial<TimelineCursorPage> | null;
  return {
    content: Array.isArray(data?.content) ? data.content : [],
    hasMore: Boolean(data?.hasMore),
    nextCursorTs:
      typeof data?.nextCursorTs === "number" ? data.nextCursorTs : null,
    nextCursorId:
      typeof data?.nextCursorId === "number" ? data.nextCursorId : null,
    size: typeof data?.size === "number" ? data.size : (filters.size ?? DEFAULT_PAGE_SIZE),
  };
};

export const getPerformance = async (
  token?: string,
): Promise<WorkflowPerformanceItem[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/performance`,
    token,
    "Failed to fetch performance",
  );

  return response.json();
};

export const getPerformanceSummary = async (token?: string) => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/performance/summary`,
    token,
    "Failed to fetch performance summary",
  );

  return response.json();
};

export const getWorkflowHealth = async (
  token?: string,
): Promise<WorkflowHealthItem[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/performance/health`,
    token,
    "Failed to fetch workflow health",
  );

  return response.json();
};

export const getObservabilityOverview = async (
  token?: string,
): Promise<ObservabilityOverview> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/observability/overview`,
    token,
    "Failed to fetch observability overview",
  );
  return response.json();
};

export const getTraceCorrelation = async (
  traceId: string,
  token?: string,
): Promise<TraceCorrelationResponse> => {
  const cleaned = encodeURIComponent(traceId.trim());
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/observability/traces/${cleaned}`,
    token,
    "Failed to fetch trace correlation",
  );
  return response.json();
};

export const createWorkflow = async (
  payload: CreateWorkflowPayload,
  token?: string,
): Promise<Workflow> => {
  const traceCtx = generateTraceContext();
  const res = await fetch(`${API_BASE_URL}/api/v1/workflows`, {
    method: "POST",
    headers: createHeaders(token, traceCtx),
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/workflows`,
      res.status,
      traceCtx,
    );
    throw new Error(
      `Failed to create workflow (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})`,
    );
  }
  return res.json();
};

export const getWorkflowById = async (
  workflowId: number,
  token?: string,
): Promise<Workflow> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}`,
    token,
    "Failed to fetch workflow",
  );
  return response.json();
};

export const getWorkflowTriggers = async (
  workflowId: number,
  token?: string,
): Promise<WorkflowTriggersResponse> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/triggers?page=0&size=100`,
    token,
    "Failed to fetch workflow trigger configuration",
  );
  return response.json();
};

export const getWorkflowExecutionsPage = async (
  workflowId: number,
  token?: string,
  page = 0,
  size = 20,
): Promise<PageEnvelope<WorkflowExecution>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions?page=${page}&size=${size}`,
    token,
    "Failed to fetch workflow executions",
  );
  const data = (await response.json()) as
    | WorkflowExecution[]
    | PageEnvelope<WorkflowExecution>;
  return unwrapPageEnvelope(data, page, size);
};

export const getWorkflowAnalyticsById = async (
  workflowId: number,
  token?: string,
): Promise<WorkflowExecutionAnalytics> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/analytics`,
    token,
    "Failed to fetch workflow analytics",
  );
  return response.json();
};

export const triggerWorkflowAction = async (
  workflowId: number,
  action: WorkflowLifecycleAction,
  token?: string,
): Promise<Workflow> => {
  const traceCtx = generateTraceContext();
  const url = `${API_BASE_URL}/api/v1/workflows/${workflowId}/${action}`;
  const res = await fetch(url, {
    method: "PATCH",
    headers: createHeaders(token, traceCtx),
  });
  if (!res.ok) {
    if (res.status === 401 && token) {
      clearStoredAuthToken();
    }
    const safeCtx = createSafeApiErrorContext(url, res.status, traceCtx);
    throw new Error(
      `Failed to ${action} workflow (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})`,
    );
  }
  return res.json();
};

const mutateWithCorrelation = async <T>(
  url: string,
  method: "POST" | "PUT" | "DELETE" | "PATCH",
  token?: string,
  body?: unknown,
  errorLabel = "Request failed",
): Promise<T> => {
  const traceCtx = generateTraceContext();
  const res = await fetch(url, {
    method,
    headers: createHeaders(token, traceCtx),
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  });
  if (!res.ok) {
    if (res.status === 401 && token) {
      clearStoredAuthToken();
    }
    const safeCtx = createSafeApiErrorContext(url, res.status, traceCtx);
    const serverMsg = await extractSafeServerError(res);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `${errorLabel} (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as Error & { status?: number };
    err.status = safeCtx.status;
    throw err;
  }
  if (res.status === 204) {
    return undefined as T;
  }
  return res.json();
};

export const updateWorkflow = async (
  workflowId: number,
  payload: CreateWorkflowPayload & { expectedVersion: number },
  token?: string,
): Promise<import("@/types/workflow").WorkflowVersionDetail> => {
  return mutateWithCorrelation<import("@/types/workflow").WorkflowVersionDetail>(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}`,
    "PUT",
    token,
    payload,
    "Failed to update workflow",
  );
};

export const getWorkflowVersions = async (
  workflowId: number,
  token?: string,
): Promise<import("@/types/workflow").WorkflowVersionSummary[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/versions`,
    token,
    "Failed to fetch workflow versions",
  );
  return response.json();
};

export const getWorkflowVersion = async (
  workflowId: number,
  versionNumber: number,
  token?: string,
): Promise<import("@/types/workflow").WorkflowVersionDetail> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/versions/${versionNumber}`,
    token,
    "Failed to fetch workflow version",
  );
  return response.json();
};

export const startWorkflowExecution = async (
  workflowId: number,
  versionNumber?: number,
  token?: string,
  input?: Record<string, unknown>,
  idempotencyKey?: string,
): Promise<WorkflowExecution> => {
  const payload: {
    versionNumber?: number;
    input?: Record<string, unknown>;
  } = {};
  if (versionNumber !== undefined) {
    payload.versionNumber = versionNumber;
  }
  if (input !== undefined && Object.keys(input).length > 0) {
    payload.input = input;
  }
  return mutateWithCorrelationIdempotent<WorkflowExecution>(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions`,
    "POST",
    token,
    payload,
    "Failed to start workflow execution",
    idempotencyKey,
  );
};

export const getWorkflowExecutionById = async (
  workflowId: number,
  executionId: number,
  token?: string,
): Promise<WorkflowExecution> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions/${executionId}`,
    token,
    "Failed to fetch workflow execution",
  );
  return response.json();
};

export const getWorkflowExecutionTasks = async (
  workflowId: number,
  executionId: number,
  token?: string,
): Promise<WorkflowTaskNode[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions/${executionId}/tasks`,
    token,
    "Failed to fetch execution tasks",
  );
  const data = (await response.json()) as
    | WorkflowTaskNode[]
    | PageEnvelope<WorkflowTaskNode>;
  return unwrapPageEnvelope(data, 0, 200).content;
};

export const getWorkflowExecutionChildren = async (
  workflowId: number,
  executionId: number,
  token?: string,
): Promise<WorkflowExecution[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions/${executionId}/children`,
    token,
    "Failed to fetch child executions",
  );
  return response.json();
};

export const verifyUserProfile = async (
  token?: string,
): Promise<ApiEnvelope<string>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/users/profile`,
    token,
    "Failed to verify user profile",
  );
  return response.json();
};

export const verifyAdminAccess = async (
  token?: string,
): Promise<ApiEnvelope<string>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/users/admin`,
    token,
    "Failed to verify admin access",
  );
  return response.json();
};

export const getTenantSecrets = async (
  token?: string,
): Promise<SecretMetadata[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/secrets`,
    token,
    "Failed to fetch tenant secrets",
  );
  return response.json();
};

export const createOrUpdateTenantSecret = async (
  payload: CreateSecretInput,
  token?: string,
): Promise<SecretMetadata> => {
  return mutateWithCorrelation<SecretMetadata>(
    `${API_BASE_URL}/api/v1/secrets`,
    "POST",
    token,
    payload,
    "Failed to save tenant secret",
  );
};

export const deleteTenantSecret = async (
  id: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/secrets/${id}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete tenant secret",
  );
};

export const getUserRoleAudit = async (
  userId: number,
  token?: string,
): Promise<AuthRoleAudit[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/admin/auth/users/${userId}/role-audit`,
    token,
    "Failed to fetch role audit history",
  );
  const envelope = (await response.json()) as ApiEnvelope<AuthRoleAudit[]>;
  return Array.isArray(envelope?.data) ? envelope.data : [];
};

export const updateUserRole = async (
  userId: number,
  payload: RoleUpdateInput,
  token?: string,
): Promise<AuthRoleAudit> => {
  const envelope = await mutateWithCorrelation<ApiEnvelope<AuthRoleAudit>>(
    `${API_BASE_URL}/api/v1/admin/auth/users/${userId}/role`,
    "POST",
    token,
    payload,
    "Failed to update user role",
  );
  return envelope.data;
};

const mutateWithCorrelationIdempotent = async <T>(
  url: string,
  method: "POST" | "PUT" | "DELETE" | "PATCH",
  token?: string,
  body?: unknown,
  errorLabel = "Request failed",
  idempotencyKey?: string,
): Promise<T> => {
  const traceCtx = generateTraceContext();
  const headers: HeadersInit = {
    "Content-Type": "application/json",
    traceparent: traceCtx.traceparent,
    "X-Request-ID": traceCtx.correlationId,
    "X-Correlation-ID": traceCtx.correlationId,
  };
  // Include Idempotency-Key header if provided (optional per backend contract)
  if (idempotencyKey !== undefined && idempotencyKey !== null) {
    headers["Idempotency-Key"] = idempotencyKey;
  }
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  const res = await fetch(url, {
    method,
    headers,
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  });
  if (!res.ok) {
    if (res.status === 401 && token) {
      clearStoredAuthToken();
    }
    const safeCtx = createSafeApiErrorContext(url, res.status, traceCtx);
    const serverMsg = await extractSafeServerError(res);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `${errorLabel} (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as Error & { status?: number };
    err.status = safeCtx.status;
    throw err;
  }
  if (res.status === 204) {
    return undefined as T;
  }
  return res.json();
};

export const revokeUserTokens = async (
  userId: number,
  reason: string | undefined,
  token?: string,
): Promise<TokenRevocationResult> => {
  const envelope =
    await mutateWithCorrelation<ApiEnvelope<TokenRevocationResult>>(
      `${API_BASE_URL}/api/v1/admin/auth/users/${userId}/revoke`,
      "POST",
      token,
      reason ? { reason } : {},
      "Failed to revoke user tokens",
    );
  return envelope.data;
};

export const getSigningKeyMetadata = async (
  token?: string,
): Promise<SigningKeyMetadata> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/admin/auth/keys`,
    token,
    "Failed to fetch signing key metadata",
  );
  const envelope = (await response.json()) as ApiEnvelope<SigningKeyMetadata>;
  return envelope?.data ?? {};
};

export const createSchedule = async (
  payload: CreateSchedulePayload,
  token?: string,
): Promise<WorkflowSchedule> => {
  return mutateWithCorrelation<WorkflowSchedule>(
    `${API_BASE_URL}/api/v1/schedules`,
    "POST",
    token,
    payload,
    "Failed to create schedule",
  );
};

export const getSchedulesPage = async (
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<WorkflowSchedule>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/schedules?page=${page}&size=${size}`,
    token,
    "Failed to fetch schedules",
  );
  const data = (await response.json()) as
    | WorkflowSchedule[]
    | PageEnvelope<WorkflowSchedule>;
  return unwrapPageEnvelope(data, page, size);
};

export const getScheduleById = async (
  scheduleId: number,
  token?: string,
): Promise<WorkflowSchedule> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}`,
    token,
    "Failed to fetch schedule",
  );
  return response.json();
};

export const updateSchedule = async (
  scheduleId: number,
  payload: UpdateSchedulePayload,
  token?: string,
): Promise<WorkflowSchedule> => {
  return mutateWithCorrelation<WorkflowSchedule>(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}`,
    "PUT",
    token,
    payload,
    "Failed to update schedule",
  );
};

export const deleteSchedule = async (
  scheduleId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete schedule",
  );
};

export const triggerScheduleLifecycle = async (
  scheduleId: number,
  action: ScheduleLifecycleAction,
  token?: string,
): Promise<WorkflowSchedule> => {
  return mutateWithCorrelation<WorkflowSchedule>(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}/${action}`,
    "POST",
    token,
    undefined,
    `Failed to ${action} schedule`,
  );
};

export const getScheduleExecutionsPage = async (
  scheduleId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<ScheduleExecution>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}/executions?page=${page}&size=${size}`,
    token,
    "Failed to fetch schedule executions",
  );
  const data = (await response.json()) as
    | ScheduleExecution[]
    | PageEnvelope<ScheduleExecution>;
  return unwrapPageEnvelope(data, page, size);
};

export const getScheduleNextFire = async (
  scheduleId: number,
  count = 5,
  token?: string,
): Promise<NextFirePreview> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/schedules/${scheduleId}/next-fire?count=${count}`,
    token,
    "Failed to fetch schedule next fire preview",
  );
  return response.json();
};

export const previewCronSchedule = async (
  cronExpression: string,
  timezone: string,
  count = 5,
  token?: string,
): Promise<NextFirePreview> => {
  const query = new URLSearchParams({
    cronExpression,
    timezone,
    count: String(count),
  });
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/schedules/preview?${query.toString()}`,
    token,
    "Failed to preview cron schedule",
  );
  return response.json();
};

export interface AuthCredentialsPayload {
  email: string;
  password: string;
}

export interface RegisteredUser {
  id: number;
  email: string;
  role?: string;
}

export interface AuthApiError extends Error {
  status?: number;
  correlationId?: string;
  traceId?: string;
}

export const registerUser = async (
  payload: AuthCredentialsPayload,
): Promise<RegisteredUser> => {
  const traceCtx = generateTraceContext();
  const response = await fetch(`${API_BASE_URL}/api/v1/users/register`, {
    method: "POST",
    headers: createHeaders(undefined, traceCtx),
    body: JSON.stringify(payload),
  });
  if (!response.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/users/register`,
      response.status,
      traceCtx,
    );
    const serverMsg = await extractSafeServerError(response);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `Registration failed (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as AuthApiError;
    err.status = safeCtx.status;
    err.correlationId = safeCtx.correlationId;
    err.traceId = safeCtx.traceId;
    throw err;
  }
  const envelope = (await response.json()) as ApiEnvelope<RegisteredUser>;
  return envelope.data;
};

export const loginUser = async (
  payload: AuthCredentialsPayload,
): Promise<string> => {
  const traceCtx = generateTraceContext();
  const response = await fetch(`${API_BASE_URL}/api/v1/users/login`, {
    method: "POST",
    headers: createHeaders(undefined, traceCtx),
    body: JSON.stringify(payload),
  });
  if (!response.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/users/login`,
      response.status,
      traceCtx,
    );
    const serverMsg = await extractSafeServerError(response);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `Sign in failed (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as AuthApiError;
    err.status = safeCtx.status;
    err.correlationId = safeCtx.correlationId;
    err.traceId = safeCtx.traceId;
    throw err;
  }
  const envelope = (await response.json()) as ApiEnvelope<string>;
  if (!envelope?.data || typeof envelope.data !== "string") {
    throw new Error("Sign in response did not include an access token.");
  }
  return envelope.data;
};

export const logoutUser = async (token: string): Promise<void> => {
  const traceCtx = generateTraceContext();
  const response = await fetch(`${API_BASE_URL}/api/v1/users/logout`, {
    method: "POST",
    headers: createHeaders(token, traceCtx),
  });
  if (!response.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/users/logout`,
      response.status,
      traceCtx,
    );
    const serverMsg = await extractSafeServerError(response);
    const suffix = serverMsg ? `: ${serverMsg}` : "";
    const err = new Error(
      `Sign out failed (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})${suffix}`,
    ) as Error & { status?: number };
    err.status = safeCtx.status;
    throw err;
  }
};

export const getCapabilitiesPage = async (
  query: CapabilityListQuery = {},
  token?: string,
): Promise<PageEnvelope<Capability>> => {
  const page = query.page ?? 0;
  const size = query.size ?? DEFAULT_PAGE_SIZE;
  const params = new URLSearchParams({
    page: String(page),
    size: String(size),
  });
  if (query.status) {
    params.set("status", query.status);
  }
  if (query.category && query.category.trim() !== "") {
    params.set("category", query.category.trim());
  }
  if (query.q && query.q.trim() !== "") {
    params.set("q", query.q.trim());
  }
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/capabilities?${params.toString()}`,
    token,
    "Failed to fetch capabilities",
  );
  const data = (await response.json()) as Capability[] | PageEnvelope<Capability>;
  return unwrapPageEnvelope(data, page, size);
};

export const getCapabilityLatest = async (
  capabilityKey: string,
  token?: string,
): Promise<Capability> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/capabilities/${encodeURIComponent(capabilityKey)}`,
    token,
    "Failed to fetch capability",
  );
  return response.json();
};

export const getCapabilityVersion = async (
  capabilityKey: string,
  version: string,
  token?: string,
): Promise<Capability> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/capabilities/${encodeURIComponent(capabilityKey)}/versions/${encodeURIComponent(version)}`,
    token,
    "Failed to fetch capability version",
  );
  return response.json();
};

export const registerCapability = async (
  payload: RegisterCapabilityPayload,
  token?: string,
): Promise<Capability> => {
  return mutateWithCorrelation<Capability>(
    `${API_BASE_URL}/api/v1/capabilities`,
    "POST",
    token,
    payload,
    "Failed to register capability",
  );
};

export const deprecateCapability = async (
  capabilityKey: string,
  version: string,
  payload: DeprecateCapabilityPayload,
  token?: string,
): Promise<Capability> => {
  return mutateWithCorrelation<Capability>(
    `${API_BASE_URL}/api/v1/capabilities/${encodeURIComponent(capabilityKey)}/versions/${encodeURIComponent(version)}/deprecate`,
    "POST",
    token,
    payload,
    "Failed to deprecate capability",
  );
};

// ── Step 60/62: Human-in-the-Loop Approvals & Signals ────────────────────────

export const getHumanWaitsPage = async (
  query: HumanWaitListQuery = {},
  token?: string,
): Promise<PageEnvelope<HumanWait>> => {
  const page = query.page ?? 0;
  const size = query.size ?? DEFAULT_PAGE_SIZE;
  const params = new URLSearchParams({
    page: String(page),
    size: String(size),
  });
  if (query.status) {
    params.set("status", query.status);
  }
  if (query.executionId !== undefined && Number.isFinite(query.executionId)) {
    params.set("executionId", String(query.executionId));
  }
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/human-waits?${params.toString()}`,
    token,
    "Failed to fetch human waits",
  );
  const data = (await response.json()) as HumanWait[] | PageEnvelope<HumanWait>;
  return unwrapPageEnvelope(data, page, size);
};

export const getHumanWaitById = async (
  waitId: number,
  token?: string,
): Promise<HumanWait> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/human-waits/${waitId}`,
    token,
    "Failed to fetch human wait",
  );
  return response.json();
};

export const respondToHumanWait = async (
  waitId: number,
  payload: RespondHumanWaitPayload,
  token?: string,
): Promise<HumanWait> => {
  return mutateWithCorrelation<HumanWait>(
    `${API_BASE_URL}/api/v1/human-waits/${waitId}/respond`,
    "POST",
    token,
    payload,
    "Failed to submit human wait response",
  );
};

export const cancelHumanWait = async (
  waitId: number,
  token?: string,
): Promise<HumanWait> => {
  return mutateWithCorrelation<HumanWait>(
    `${API_BASE_URL}/api/v1/human-waits/${waitId}/cancel`,
    "POST",
    token,
    undefined,
    "Failed to cancel human wait",
  );
};

export const retryHumanWaitResume = async (
  waitId: number,
  token?: string,
): Promise<HumanWait> => {
  return mutateWithCorrelation<HumanWait>(
    `${API_BASE_URL}/api/v1/human-waits/${waitId}/retry-resume`,
    "POST",
    token,
    undefined,
    "Failed to retry human wait resume dispatch",
  );
};

// ── Step 59/62: Webhook Triggers & Delivery Audit ────────────────────────────

export const getWebhookTriggersPage = async (
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<WebhookTrigger>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/webhooks/triggers?page=${page}&size=${size}`,
    token,
    "Failed to fetch webhook triggers",
  );
  const data = (await response.json()) as
    | WebhookTrigger[]
    | PageEnvelope<WebhookTrigger>;
  return unwrapPageEnvelope(data, page, size);
};

export const createWebhookTrigger = async (
  payload: CreateWebhookTriggerPayload,
  token?: string,
): Promise<WebhookTrigger> => {
  return mutateWithCorrelation<WebhookTrigger>(
    `${API_BASE_URL}/api/v1/webhooks/triggers`,
    "POST",
    token,
    payload,
    "Failed to register webhook trigger",
  );
};

export const enableWebhookTrigger = async (
  triggerId: number,
  token?: string,
): Promise<WebhookTrigger> => {
  return mutateWithCorrelation<WebhookTrigger>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/enable`,
    "POST",
    token,
    undefined,
    "Failed to enable webhook trigger",
  );
};

export const disableWebhookTrigger = async (
  triggerId: number,
  token?: string,
): Promise<WebhookTrigger> => {
  return mutateWithCorrelation<WebhookTrigger>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/disable`,
    "POST",
    token,
    undefined,
    "Failed to disable webhook trigger",
  );
};

export const deleteWebhookTrigger = async (
  triggerId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete webhook trigger",
  );
};

export const getWebhookDeliveriesPage = async (
  triggerId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<WebhookDelivery>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/deliveries?page=${page}&size=${size}`,
    token,
    "Failed to fetch webhook deliveries",
  );
  const data = (await response.json()) as
    | WebhookDelivery[]
    | PageEnvelope<WebhookDelivery>;
  return unwrapPageEnvelope(data, page, size);
};

// ── GitHub Connector API ──────────────────────────────────────────

export interface GitHubConnection {
  id: number;
  userId: number;
  provider: string;
  externalAccountId: string;
  encryptedRefTokenRef?: string | null;
  status: "active" | "revoked" | "expired";
  createdAt: number;
  updatedAt: number;
}

export interface GitHubConnectionCreatePayload {
  installationId: string;
  scopes: string;
}

export interface GitHubConnectionDetail {
  id: number;
  userId: number;
  provider: string;
  externalAccountId: string;
  scopes: string;
  status: string;
  encryptedRefTokenRef?: string;
  createdAt: number;
  updatedAt: number;
}

export interface GitHubRepository {
  id: number;
  name: string;
  fullName: string;
  description?: string | null;
  private: boolean;
  pushableBranches?: string[] | null;
  language?: string | null;
}

export interface GitHubTriggerConfiguration {
  id: number;
  triggerKey: string;
  name: string;
  eventType: string;
  repositoryFullName?: string | null;
  workflowId?: number | null;
  status: "configured" | "active" | "disabled" | "failed";
  createdAt: number;
  updatedAt: number;
}

export interface GitHubTriggerCreatePayload {
  workflowId: number;
  triggerKey: string;
  name: string;
  eventType: string;
  repositoryFullName?: string | null;
  signingSecret?: string;
  replayWindowSeconds?: number;
}

export interface GitHubDelivery {
  id: number;
  triggerId: number;
  deliveryId: string;
  eventType: string;
  requestTimestamp: number;
  status: WebhookDeliveryStatus;
  executionId?: number | null;
  failureReason?: string | null;
  receivedAt: number;
  maxAttempts: number;
  attemptCount: number;
  nextAttemptAt: number;
}

export const getGitHubConnectionsPage = async (
  token?: string,
  page = 0,
  size = 20,
): Promise<PageEnvelope<GitHubConnection>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/github/connections?page=${page}&size=${size}`,
    token,
    "Failed to fetch GitHub connections",
  );
  const data = (await response.json()) as
    | GitHubConnection[]
    | PageEnvelope<GitHubConnection>;
  return unwrapPageEnvelope(data, page, size);
};

export const createGitHubConnection = async (
  payload: GitHubConnectionCreatePayload,
  token?: string,
): Promise<GitHubConnectionDetail> => {
  const traceCtx = generateTraceContext();
  const res = await fetch(`${API_BASE_URL}/api/v1/github/connect`, {
    method: "POST",
    headers: createHeaders(token, traceCtx),
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/github/connect`,
      res.status,
      traceCtx,
    );
    throw new Error(
      `Failed to create GitHub connection (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})`,
    );
  }
  return res.json();
};

export const getGitHubTriggerConfigurationsPage = async (
  token?: string,
  page = 0,
  size = 20,
): Promise<PageEnvelope<GitHubTriggerConfiguration>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/github/triggers?page=${page}&size=${size}`,
    token,
    "Failed to fetch GitHub trigger configurations",
  );
  const data = (await response.json()) as
    | GitHubTriggerConfiguration[]
    | PageEnvelope<GitHubTriggerConfiguration>;
  return unwrapPageEnvelope(data, page, size);
};

export const createGitHubTrigger = async (
  payload: GitHubTriggerCreatePayload,
  token?: string,
): Promise<GitHubTriggerConfiguration> => {
  const traceCtx = generateTraceContext();
  const res = await fetch(`${API_BASE_URL}/api/v1/github/triggers`, {
    method: "POST",
    headers: createHeaders(token, traceCtx),
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/github/triggers`,
      res.status,
      traceCtx,
    );
    throw new Error(
      `Failed to create GitHub trigger (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})`,
    );
  }
  return res.json();
};

export const deleteGitHubTrigger = async (
  triggerId: number,
  token?: string,
): Promise<void> => {
  const traceCtx = generateTraceContext();
  const res = await fetch(`${API_BASE_URL}/api/v1/github/triggers/${triggerId}`, {
    method: "DELETE",
    headers: createHeaders(token, traceCtx),
  });
  if (!res.ok) {
    if (res.status === 401 && token) {
      clearStoredAuthToken();
    }
    const safeCtx = createSafeApiErrorContext(
      `${API_BASE_URL}/api/v1/github/triggers/${triggerId}`,
      res.status,
      traceCtx,
    );
    throw new Error(
      `Failed to delete GitHub trigger (status=${safeCtx.status}, correlationId=${safeCtx.correlationId}, traceId=${safeCtx.traceId})`,
    );
  }
};

export const getGitHubDeliveriesPage = async (
  triggerId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<GitHubDelivery>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/deliveries?page=${page}&size=${size}`,
    token,
    "Failed to fetch GitHub deliveries",
  );
  const data = (await response.json()) as
    | GitHubDelivery[]
    | PageEnvelope<GitHubDelivery>;
  return unwrapPageEnvelope(data, page, size);
};

export const updateWebhookTrigger = async (
  triggerId: number,
  payload: UpdateWebhookTriggerPayload,
  token?: string,
): Promise<WebhookTrigger> => {
  return mutateWithCorrelation<WebhookTrigger>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}`,
    "PUT",
    token,
    payload,
    "Failed to update webhook trigger",
  );
};

export const rotateWebhookTriggerSecret = async (
  triggerId: number,
  token?: string,
): Promise<WebhookTrigger> => {
  return mutateWithCorrelation<WebhookTrigger>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/rotate-secret`,
    "POST",
    token,
    undefined,
    "Failed to rotate webhook trigger secret",
  );
};

export const testWebhookTrigger = async (
  triggerId: number,
  payload: WebhookTriggerTestRequest,
  token?: string,
): Promise<WebhookTriggerTestResponse> => {
  return mutateWithCorrelation<WebhookTriggerTestResponse>(
    `${API_BASE_URL}/api/v1/webhooks/triggers/${triggerId}/test`,
    "POST",
    token,
    payload,
    "Failed to test webhook trigger",
  );
};

// ── Slice 1B-2: Form Triggers & Public Hosted Form ───────────────────────────

export const getFormTriggersPage = async (
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<FormTrigger>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/forms/triggers?page=${page}&size=${size}`,
    token,
    "Failed to fetch form triggers",
  );
  const data = (await response.json()) as
    | FormTrigger[]
    | PageEnvelope<FormTrigger>;
  return unwrapPageEnvelope(data, page, size);
};

export const createFormTrigger = async (
  payload: CreateFormTriggerPayload,
  token?: string,
): Promise<FormTrigger> => {
  return mutateWithCorrelation<FormTrigger>(
    `${API_BASE_URL}/api/v1/forms/triggers`,
    "POST",
    token,
    payload,
    "Failed to register form trigger",
  );
};

export const enableFormTrigger = async (
  triggerId: number,
  token?: string,
): Promise<FormTrigger> => {
  return mutateWithCorrelation<FormTrigger>(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}/enable`,
    "POST",
    token,
    undefined,
    "Failed to enable form trigger",
  );
};

export const disableFormTrigger = async (
  triggerId: number,
  token?: string,
): Promise<FormTrigger> => {
  return mutateWithCorrelation<FormTrigger>(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}/disable`,
    "POST",
    token,
    undefined,
    "Failed to disable form trigger",
  );
};

export const deleteFormTrigger = async (
  triggerId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete form trigger",
  );
};

export const getFormSubmissionsPage = async (
  triggerId: number,
  token?: string,
  page = 0,
  size = DEFAULT_PAGE_SIZE,
): Promise<PageEnvelope<FormSubmission>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}/submissions?page=${page}&size=${size}`,
    token,
    "Failed to fetch form submissions",
  );
  const data = (await response.json()) as
    | FormSubmission[]
    | PageEnvelope<FormSubmission>;
  return unwrapPageEnvelope(data, page, size);
};

export const updateFormTrigger = async (
  triggerId: number,
  payload: UpdateFormTriggerPayload,
  token?: string,
): Promise<FormTrigger> => {
  return mutateWithCorrelation<FormTrigger>(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}`,
    "PUT",
    token,
    payload,
    "Failed to update form trigger",
  );
};

export const testFormTrigger = async (
  triggerId: number,
  payload: Record<string, unknown>,
  token?: string,
): Promise<FormTriggerTestResponse> => {
  return mutateWithCorrelation<FormTriggerTestResponse>(
    `${API_BASE_URL}/api/v1/forms/triggers/${triggerId}/test`,
    "POST",
    token,
    payload,
    "Failed to test form trigger",
  );
};

export class PublicFormApiError extends Error {
  status: number;
  retryAfterSeconds?: number;

  constructor(message: string, status: number, retryAfterSeconds?: number) {
    super(message);
    this.name = "PublicFormApiError";
    this.status = status;
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

async function parsePublicFormError(
  response: Response,
  fallbackMessage: string,
): Promise<PublicFormApiError> {
  const retryAfterRaw = response.headers.get("Retry-After");
  const retryAfterParsed = retryAfterRaw ? Number(retryAfterRaw) : NaN;
  const retryAfterSeconds = Number.isFinite(retryAfterParsed)
    ? retryAfterParsed
    : undefined;
  let message = fallbackMessage;
  try {
    const body = (await response.json()) as {
      error?: string;
      message?: string;
    };
    if (body?.error) {
      message = body.error;
    } else if (body?.message) {
      message = body.message;
    }
  } catch {
    // Keep fallback message when body is non-JSON
  }
  return new PublicFormApiError(message, response.status, retryAfterSeconds);
}

/**
 * Unauthenticated public form metadata lookup.
 * Never attaches Authorization headers and never clears any stored user session.
 */
export const getPublicFormMetadata = async (
  formKey: string,
): Promise<PublicFormMetadata> => {
  const response = await fetch(
    `${API_BASE_URL}/api/v1/forms/public/${encodeURIComponent(formKey)}`,
    {
      method: "GET",
      cache: "no-store",
    },
  );
  if (!response.ok) {
    throw await parsePublicFormError(response, "Form is unavailable");
  }
  return (await response.json()) as PublicFormMetadata;
};

/**
 * Unauthenticated public form submission with mandatory Idempotency-Key.
 * Never attaches Authorization headers and never clears any stored user session.
 */
export const submitPublicForm = async (
  formKey: string,
  payload: Record<string, unknown>,
  idempotencyKey: string,
): Promise<FormSubmitResponse> => {
  const response = await fetch(
    `${API_BASE_URL}/api/v1/forms/submit/${encodeURIComponent(formKey)}`,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Idempotency-Key": idempotencyKey,
      },
      body: JSON.stringify(payload),
    },
  );
  if (!response.ok) {
    throw await parsePublicFormError(response, "Failed to submit form");
  }
  return (await response.json()) as FormSubmitResponse;
};

// ---------------------------------------------------------------------------
// Step 65 / Step 68: Agent Registry (/api/v1/agents)
// ---------------------------------------------------------------------------

export const getAgentsPage = async (
  query: AgentListQuery = {},
  token?: string,
): Promise<PageEnvelope<Agent>> => {
  const page = query.page ?? 0;
  const size = query.size ?? DEFAULT_PAGE_SIZE;
  const params = new URLSearchParams({
    page: String(page),
    size: String(size),
  });
  if (query.status) {
    params.set("status", query.status);
  }
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/agents?${params.toString()}`,
    token,
    "Failed to fetch agents",
  );
  const data = (await response.json()) as Agent[] | PageEnvelope<Agent>;
  return unwrapPageEnvelope(data, page, size);
};

export const getAgentById = async (
  agentId: number,
  token?: string,
): Promise<Agent> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/agents/${agentId}`,
    token,
    "Failed to fetch agent",
  );
  return response.json();
};

export const createAgent = async (
  payload: CreateAgentPayload,
  token?: string,
): Promise<Agent> => {
  return mutateWithCorrelation<Agent>(
    `${API_BASE_URL}/api/v1/agents`,
    "POST",
    token,
    payload,
    "Failed to register agent",
  );
};

export const updateAgent = async (
  agentId: number,
  payload: UpdateAgentPayload,
  token?: string,
): Promise<Agent> => {
  return mutateWithCorrelation<Agent>(
    `${API_BASE_URL}/api/v1/agents/${agentId}`,
    "PATCH",
    token,
    payload,
    "Failed to update agent",
  );
};

export const deleteAgent = async (
  agentId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/agents/${agentId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete agent",
  );
};

export const getExecutionAgentMessages = async (
  workflowId: number,
  executionId: number,
  token?: string,
): Promise<AgentMessage[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/workflows/${workflowId}/executions/${executionId}/agent-messages`,
    token,
    "Failed to fetch agent handoff messages",
  );
  return response.json();
};

// ---------------------------------------------------------------------------
// Step 66 / Step 68: Shared Organizational Memory (/api/v1/memory)
// ---------------------------------------------------------------------------

export const getMemoryEntriesPage = async (
  query: MemoryListQuery = {},
  token?: string,
): Promise<PageEnvelope<MemoryEntry>> => {
  const page = query.page ?? 0;
  const size = query.size ?? DEFAULT_PAGE_SIZE;
  const params = new URLSearchParams({
    page: String(page),
    size: String(size),
  });
  if (query.scope) {
    params.set("scope", query.scope);
  }
  if (query.scopeKey && query.scopeKey.trim() !== "") {
    params.set("scopeKey", query.scopeKey.trim());
  }
  if (query.tag && query.tag.trim() !== "") {
    params.set("tag", query.tag.trim());
  }
  if (query.sourceAgentKey && query.sourceAgentKey.trim() !== "") {
    params.set("sourceAgentKey", query.sourceAgentKey.trim());
  }
  if (query.keyPrefix && query.keyPrefix.trim() !== "") {
    params.set("keyPrefix", query.keyPrefix.trim());
  }
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/memory?${params.toString()}`,
    token,
    "Failed to fetch organizational memory entries",
  );
  const data = (await response.json()) as
    | MemoryEntry[]
    | PageEnvelope<MemoryEntry>;
  return unwrapPageEnvelope(data, page, size);
};

export const lookupMemoryEntry = async (
  scope: MemoryScope,
  memoryKey: string,
  scopeKey?: string,
  token?: string,
): Promise<MemoryEntry> => {
  const params = new URLSearchParams({
    scope,
    memoryKey: memoryKey.trim(),
  });
  if (scopeKey && scopeKey.trim() !== "") {
    params.set("scopeKey", scopeKey.trim());
  }
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/memory/lookup?${params.toString()}`,
    token,
    "Failed to lookup memory entry",
  );
  return response.json();
};

export const upsertMemoryEntry = async (
  payload: UpsertMemoryPayload,
  token?: string,
): Promise<MemoryEntry> => {
  return mutateWithCorrelation<MemoryEntry>(
    `${API_BASE_URL}/api/v1/memory`,
    "PUT",
    token,
    payload,
    "Failed to upsert memory entry",
  );
};

export const deleteMemoryEntry = async (
  entryId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/memory/${entryId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete memory entry",
  );
};

export const searchSemanticMemory = async (
  payload: import("@/types/memory").SemanticSearchRequest,
  token?: string,
): Promise<import("@/types/memory").SemanticSearchResponse> => {
  return mutateWithCorrelation<import("@/types/memory").SemanticSearchResponse>(
    `${API_BASE_URL}/api/v1/memory/search/semantic`,
    "POST",
    token,
    payload,
    "Semantic memory search failed",
  );
};

export const getSemanticMemoryStatus = async (
  token?: string,
): Promise<import("@/types/memory").SemanticIndexStatus> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/memory/semantic/status`,
    token,
    "Failed to load semantic memory status",
  );
  return response.json();
};

// ============================================================
// Phase 2: Native App Connectors API (/api/v1/connectors)
// ============================================================

export const getConnectorProviders = async (
  token?: string,
): Promise<ConnectorProviderDescriptor[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/providers`,
    token,
    "Failed to load connector providers",
  );
  return response.json();
};

export const getConnectorConnections = async (
  token?: string,
  provider?: ConnectorProviderType,
): Promise<ConnectorConnection[]> => {
  const qs = provider ? `?provider=${encodeURIComponent(provider)}` : "";
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/connections${qs}`,
    token,
    "Failed to load connector connections",
  );
  return response.json();
};

export const createConnectorConnection = async (
  payload: CreateConnectorConnectionPayload,
  token?: string,
): Promise<ConnectorConnection> => {
  return mutateWithCorrelation<ConnectorConnection>(
    `${API_BASE_URL}/api/v1/connectors/connections`,
    "POST",
    token,
    payload,
    "Failed to create connector connection",
  );
};

export const deleteConnectorConnection = async (
  connectionId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/connectors/connections/${connectionId}`,
    "DELETE",
    token,
    undefined,
    "Failed to disconnect connector",
  );
};

export const getConnectorOAuthAuthorizeUrl = async (
  provider: ConnectorProviderType,
  token?: string,
): Promise<{ provider: ConnectorProviderType; authorizationUrl: string }> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/oauth/${encodeURIComponent(provider)}/authorize`,
    token,
    "Failed to initiate OAuth authorization",
  );
  return response.json();
};

export const getConnectorSubscriptions = async (
  token?: string,
  filters?: {
    provider?: ConnectorProviderType;
    workflowId?: number;
    connectionId?: number;
  },
): Promise<ConnectorSubscription[]> => {
  const params = new URLSearchParams();
  if (filters?.provider) params.set("provider", filters.provider);
  if (filters?.workflowId !== undefined) params.set("workflowId", String(filters.workflowId));
  if (filters?.connectionId !== undefined) params.set("connectionId", String(filters.connectionId));
  const qs = params.toString() ? `?${params.toString()}` : "";
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/subscriptions${qs}`,
    token,
    "Failed to load connector subscriptions",
  );
  return response.json();
};

export const createConnectorSubscription = async (
  payload: CreateConnectorSubscriptionPayload,
  token?: string,
): Promise<ConnectorSubscription> => {
  return mutateWithCorrelation<ConnectorSubscription>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions`,
    "POST",
    token,
    payload,
    "Failed to create connector subscription",
  );
};

export const updateConnectorSubscription = async (
  subscriptionId: number,
  payload: UpdateConnectorSubscriptionPayload,
  token?: string,
): Promise<ConnectorSubscription> => {
  return mutateWithCorrelation<ConnectorSubscription>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}`,
    "PUT",
    token,
    payload,
    "Failed to update connector subscription",
  );
};

export const enableConnectorSubscription = async (
  subscriptionId: number,
  token?: string,
): Promise<ConnectorSubscription> => {
  return mutateWithCorrelation<ConnectorSubscription>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}/enable`,
    "POST",
    token,
    undefined,
    "Failed to enable connector subscription",
  );
};

export const disableConnectorSubscription = async (
  subscriptionId: number,
  token?: string,
): Promise<ConnectorSubscription> => {
  return mutateWithCorrelation<ConnectorSubscription>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}/disable`,
    "POST",
    token,
    undefined,
    "Failed to disable connector subscription",
  );
};

export const rotateConnectorSubscriptionSecret = async (
  subscriptionId: number,
  token?: string,
): Promise<ConnectorSubscription> => {
  return mutateWithCorrelation<ConnectorSubscription>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}/rotate-secret`,
    "POST",
    token,
    undefined,
    "Failed to rotate subscription signing secret",
  );
};

export const deleteConnectorSubscription = async (
  subscriptionId: number,
  token?: string,
): Promise<void> => {
  return mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete connector subscription",
  );
};

export const testConnectorSubscription = async (
  subscriptionId: number,
  sampleOverrides?: Record<string, unknown>,
  token?: string,
): Promise<ConnectorTestEventResult> => {
  return mutateWithCorrelation<ConnectorTestEventResult>(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}/test`,
    "POST",
    token,
    sampleOverrides ? { sampleOverrides } : {},
    "Failed to run connector test event",
  );
};

export const getConnectorSubscriptionDeliveries = async (
  subscriptionId: number,
  page = 0,
  size = 20,
  token?: string,
): Promise<PageEnvelope<ConnectorDelivery>> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/subscriptions/${subscriptionId}/deliveries?page=${page}&size=${size}`,
    token,
    "Failed to load connector deliveries",
  );
  const data = (await response.json()) as
    | ConnectorDelivery[]
    | PageEnvelope<ConnectorDelivery>;
  return unwrapPageEnvelope(data, page, size);
};

// -----------------------------------------------------------------------------
// Admin Console APIs (/api/v1/admin/auth/**)
// -----------------------------------------------------------------------------

export interface AdminAuthSummary {
  totalUsers: number;
  adminCount: number;
  userCount: number;
  recentAuditCount: number;
  activeKeyId: string | null;
  keyCount: number;
}

export interface AdminUserSummary {
  id: number;
  email: string;
  role: string;
  enabled: boolean;
  tokensValidAfter: string | null;
}

export const getAdminAuthSummary = async (
  token?: string,
): Promise<AdminAuthSummary> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/admin/auth/summary`,
    token,
    "Failed to fetch admin auth summary",
  );
  const json = await response.json();
  return (json.data ?? json) as AdminAuthSummary;
};

export const getAdminUsers = async (
  params: { search?: string; page?: number; size?: number },
  token?: string,
): Promise<PageEnvelope<AdminUserSummary>> => {
  const sp = new URLSearchParams();
  if (params.search) sp.set("search", params.search);
  sp.set("page", String(params.page ?? 0));
  sp.set("size", String(params.size ?? 20));
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/admin/auth/users?${sp.toString()}`,
    token,
    "Failed to fetch admin users",
  );
  const json = await response.json();
  const payload = json.data ?? json;
  return unwrapPageEnvelope<AdminUserSummary>(payload, params.page ?? 0, params.size ?? 20);
};

export const getAdminRoleAudits = async (
  token?: string,
): Promise<import("@/types/organization").AuthRoleAudit[]> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/admin/auth/role-audits`,
    token,
    "Failed to fetch role audit log",
  );
  const json = await response.json();
  return (json.data ?? []) as import("@/types/organization").AuthRoleAudit[];
};

export const rotateSigningKey = async (
  kid?: string,
  token?: string,
): Promise<import("@/types/organization").SigningKeyMetadata> => {
  const res = await mutateWithCorrelation<{ data?: import("@/types/organization").SigningKeyMetadata }>(
    `${API_BASE_URL}/api/v1/admin/auth/keys/rotate`,
    "POST",
    token,
    kid ? { kid } : {},
    "Failed to rotate signing key",
  );
  return (res.data ?? res) as import("@/types/organization").SigningKeyMetadata;
};

export interface GoogleOAuthStatus {
  configured: boolean;
  missingVariables: string[];
  redirectUri: string;
  frontendRedirectUrl: string;
}

export const getGoogleOAuthStatus = async (
  token?: string,
): Promise<GoogleOAuthStatus> => {
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/connectors/oauth/google/status`,
    token,
    "Failed to fetch Google OAuth configuration status",
  );
  return (await response.json()) as GoogleOAuthStatus;
};


export const getHttpSyncTriggers = async (
  workflowId?: number,
  token?: string,
): Promise<import("@/types/httpTrigger").HttpSyncTrigger[]> => {
  const qs = workflowId ? `?workflowId=${encodeURIComponent(String(workflowId))}&page=0&size=50` : "?page=0&size=50";
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/http-triggers${qs}`,
    token,
    "Failed to fetch HTTP sync triggers",
  );
  const json = await response.json();
  return (Array.isArray(json) ? json : json.content ?? json.data ?? []) as import("@/types/httpTrigger").HttpSyncTrigger[];
};

export const createHttpSyncTrigger = async (
  payload: import("@/types/httpTrigger").CreateHttpSyncTriggerPayload,
  token?: string,
): Promise<import("@/types/httpTrigger").HttpSyncTrigger> => {
  return mutateWithCorrelation<import("@/types/httpTrigger").HttpSyncTrigger>(
    `${API_BASE_URL}/api/v1/http-triggers`,
    "POST",
    token,
    payload,
    "Failed to create HTTP sync trigger",
  );
};

export const updateHttpSyncTrigger = async (
  triggerId: number,
  payload: import("@/types/httpTrigger").UpdateHttpSyncTriggerPayload,
  token?: string,
): Promise<import("@/types/httpTrigger").HttpSyncTrigger> => {
  return mutateWithCorrelation<import("@/types/httpTrigger").HttpSyncTrigger>(
    `${API_BASE_URL}/api/v1/http-triggers/${triggerId}`,
    "PUT",
    token,
    payload,
    "Failed to update HTTP sync trigger",
  );
};

export const setHttpSyncTriggerEnabled = async (
  triggerId: number,
  enabled: boolean,
  token?: string,
): Promise<import("@/types/httpTrigger").HttpSyncTrigger> => {
  return mutateWithCorrelation<import("@/types/httpTrigger").HttpSyncTrigger>(
    `${API_BASE_URL}/api/v1/http-triggers/${triggerId}/${enabled ? "enable" : "disable"}`,
    "POST",
    token,
    {},
    `Failed to ${enabled ? "enable" : "disable"} HTTP sync trigger`,
  );
};

export const rotateHttpSyncTriggerKey = async (
  triggerId: number,
  token?: string,
): Promise<import("@/types/httpTrigger").HttpSyncTrigger> => {
  return mutateWithCorrelation<import("@/types/httpTrigger").HttpSyncTrigger>(
    `${API_BASE_URL}/api/v1/http-triggers/${triggerId}/rotate-key`,
    "POST",
    token,
    {},
    "Failed to rotate HTTP trigger API key",
  );
};

export const deleteHttpSyncTrigger = async (
  triggerId: number,
  token?: string,
): Promise<void> => {
  await mutateWithCorrelation<void>(
    `${API_BASE_URL}/api/v1/http-triggers/${triggerId}`,
    "DELETE",
    token,
    undefined,
    "Failed to delete HTTP sync trigger",
  );
};

// ── Phase 2: Dynamic Multi-Agent Organization Engine ─────────────────────────

export const planMissionOrganization = async (
  payload: import("@/types/missionOrg").PlanMissionRequest,
  token?: string,
): Promise<import("@/types/missionOrg").MissionOrganizationPlan> => {
  return mutateWithCorrelation<import("@/types/missionOrg").MissionOrganizationPlan>(
    `${API_BASE_URL}/api/v1/agents/missions/plan`,
    "POST",
    token,
    payload,
    "Failed to plan mission organization",
  );
};

export const provisionMissionOrganization = async (
  plan: import("@/types/missionOrg").MissionOrganizationPlan,
  workflowId?: number,
  token?: string,
): Promise<import("@/types/missionOrg").ProvisionMissionOrgResponse> => {
  return mutateWithCorrelation<import("@/types/missionOrg").ProvisionMissionOrgResponse>(
    `${API_BASE_URL}/api/v1/agents/missions/provision`,
    "POST",
    token,
    { plan, workflowId: workflowId ?? null },
    "Failed to provision mission organization",
  );
};

export const getMyOrganizations = async (
  token?: string,
): Promise<import("@/types/enterprise").MyEnterpriseOrg[]> => {
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${API_BASE_URL}/api/v1/agents/enterprise/orgs/mine`, {
    headers,
  });
  if (!res.ok) {
    throw new Error(`Failed to fetch organizations (HTTP ${res.status})`);
  }
  return res.json();
};

export const materializeMissionWorkflow = async (
  plan: import("@/types/missionOrg").MissionOrganizationPlan,
  token?: string,
  orgKey?: string,
): Promise<import("@/types/missionOrg").MaterializeMissionResponse> => {
  return mutateWithCorrelation<import("@/types/missionOrg").MaterializeMissionResponse>(
    `${API_BASE_URL}/api/v1/agents/missions/materialize`,
    "POST",
    token,
    { plan, workflowId: null, orgKey: orgKey || null },
    "Failed to create executable mission workflow",
  );
};

// ── Phase 5: Advanced Agent Coordination ─────────────────────────────────────

export const assessMissionCoordination = async (
  missionId: string,
  payload: {
    plan: import("@/types/missionOrg").MissionOrganizationPlan;
    taskStatuses: Record<string, string>;
    agentAvailability?: Record<string, string>;
    pendingApprovalTaskKeys?: string[];
    activeConflictIds?: string[];
  },
  token?: string,
): Promise<import("@/types/missionCoordination").CoordinatorAssessment> => {
  return mutateWithCorrelation<
    import("@/types/missionCoordination").CoordinatorAssessment
  >(
    `${API_BASE_URL}/api/v1/agents/missions/${encodeURIComponent(missionId)}/coordination/assess`,
    "POST",
    token,
    {
      missionId,
      plan: payload.plan,
      taskStatuses: payload.taskStatuses,
      agentAvailability: payload.agentAvailability ?? {},
      pendingApprovalTaskKeys: payload.pendingApprovalTaskKeys ?? [],
      activeConflictIds: payload.activeConflictIds ?? [],
    },
    "Failed to assess mission coordination",
  );
};

export const listMissionDelegations = async (
  missionId: string,
  workflowId: number,
  executionId: number,
  token?: string,
): Promise<import("@/types/missionCoordination").DelegationRecord[]> => {
  const qs = new URLSearchParams({
    workflowId: String(workflowId),
    executionId: String(executionId),
  });
  const response = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/agents/missions/${encodeURIComponent(missionId)}/coordination/delegations?${qs.toString()}`,
    token,
    "Failed to load mission delegations",
  );
  return (await response.json()) as import("@/types/missionCoordination").DelegationRecord[];
};

// ── Phase 6: Autonomous Mission Intelligence & Adaptive Planning ─────────────

export const assessMissionIntelligence = async (
  missionId: string,
  payload: {
    taskStatuses?: Record<string, string>;
    taskRetryCounts?: Record<string, number>;
    agentAvailability?: Record<string, string>;
    pendingApprovalTaskKeys?: string[];
    activeConflictIds?: string[];
    missingCapabilities?: string[];
    deadlineAtRisk?: boolean;
  },
  token?: string,
): Promise<import("@/types/missionIntelligence").MissionIntelligenceAssessResponse> => {
  return mutateWithCorrelation<
    import("@/types/missionIntelligence").MissionIntelligenceAssessResponse
  >(
    `${API_BASE_URL}/api/v1/agents/missions/${encodeURIComponent(missionId)}/intelligence/assess`,
    "POST",
    token,
    payload,
    "Failed to assess mission intelligence",
  );
};

export const proposeAdaptiveMissionPlan = async (
  missionId: string,
  payload: {
    reason?: string;
    changedObjective?: string;
    completedTaskKeys?: string[];
    runningTaskKeys?: string[];
    useAiPlanner?: boolean;
  },
  token?: string,
): Promise<import("@/types/missionIntelligence").ProposedAdaptivePlanResponse> => {
  return mutateWithCorrelation<
    import("@/types/missionIntelligence").ProposedAdaptivePlanResponse
  >(
    `${API_BASE_URL}/api/v1/agents/missions/${encodeURIComponent(missionId)}/intelligence/propose-plan`,
    "POST",
    token,
    payload,
    "Failed to propose adaptive mission plan",
  );
};

// ── Phase 7: AI Kernel & Model Intelligence ──────────────────────────────────

export const runKernelReasoning = async (
  missionId: string,
  payload: {
    intent: string;
    complexity?: string;
    preferredPolicy?: import("@/types/aiKernel").RoutingPolicy;
    estimatedContextTokens?: number;
    taskStatuses?: Record<string, string>;
    taskRetryCounts?: Record<string, number>;
  },
  token?: string,
): Promise<import("@/types/aiKernel").KernelDecisionResponse> => {
  return mutateWithCorrelation<import("@/types/aiKernel").KernelDecisionResponse>(
    `${API_BASE_URL}/api/v1/agents/missions/kernel/${encodeURIComponent(missionId)}/reason`,
    "POST",
    token,
    payload,
    "Failed to execute AI kernel reasoning",
  );
};

// ── W1: Artifacts & Execution Runtimes ───────────────────────────────────────

export const listRuntimes = async (
  token?: string,
): Promise<import("@/types/runtime").RuntimeDescriptor[]> => {
  const res = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/runtimes`,
    token,
    "Failed to fetch execution runtimes",
  );
  return (await res.json()) as import("@/types/runtime").RuntimeDescriptor[];
};

export const listArtifacts = async (
  params: { orgKey?: string; missionId?: string } = {},
  token?: string,
): Promise<import("@/types/artifact").ArtifactMetadata[]> => {
  const qs = new URLSearchParams();
  if (params.orgKey) qs.set("orgKey", params.orgKey);
  if (params.missionId) qs.set("missionId", params.missionId);
  const query = qs.toString();
  const res = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/artifacts${query ? `?${query}` : ""}`,
    token,
    "Failed to fetch artifacts",
  );
  return (await res.json()) as import("@/types/artifact").ArtifactMetadata[];
};

export const uploadArtifactJson = async (
  payload: import("@/types/artifact").UploadArtifactJsonPayload,
  token?: string,
): Promise<import("@/types/artifact").ArtifactMetadata> => {
  return mutateWithCorrelation<import("@/types/artifact").ArtifactMetadata>(
    `${API_BASE_URL}/api/v1/artifacts`,
    "POST",
    token,
    payload,
    "Failed to upload artifact",
  );
};

export const downloadArtifactBlob = async (
  artifactId: string,
  token?: string,
): Promise<Blob> => {
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(
    `${API_BASE_URL}/api/v1/artifacts/${encodeURIComponent(artifactId)}/download`,
    { headers },
  );
  if (!res.ok) {
    throw new Error(`Failed to download artifact (HTTP ${res.status})`);
  }
  return res.blob();
};

export const deleteArtifact = async (
  artifactId: string,
  token?: string,
): Promise<void> => {
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(
    `${API_BASE_URL}/api/v1/artifacts/${encodeURIComponent(artifactId)}`,
    { method: "DELETE", headers },
  );
  if (!res.ok) {
    throw new Error(`Failed to delete artifact (HTTP ${res.status})`);
  }
};

// ── W2: Plugins, Marketplace & Capability Resolution ────────────────────────

export const listPlugins = async (
  params: { orgKey?: string } = {},
  token?: string,
): Promise<import("@/types/plugin").PluginCatalogItem[]> => {
  const qs = params.orgKey ? `?orgKey=${encodeURIComponent(params.orgKey)}` : "";
  const res = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/plugins${qs}`,
    token,
    "Failed to fetch plugin catalog",
  );
  return (await res.json()) as import("@/types/plugin").PluginCatalogItem[];
};

export const installPlugin = async (
  pluginKey: string,
  payload: { version?: string; orgKey?: string; configJson?: string },
  token?: string,
): Promise<import("@/types/plugin").PluginCatalogItem> => {
  return mutateWithCorrelation<import("@/types/plugin").PluginCatalogItem>(
    `${API_BASE_URL}/api/v1/plugins/${encodeURIComponent(pluginKey)}/install`,
    "POST",
    token,
    payload,
    "Failed to install plugin",
  );
};

export const activatePlugin = async (
  pluginKey: string,
  orgKey?: string,
  token?: string,
): Promise<import("@/types/plugin").PluginCatalogItem> => {
  const qs = orgKey ? `?orgKey=${encodeURIComponent(orgKey)}` : "";
  return mutateWithCorrelation<import("@/types/plugin").PluginCatalogItem>(
    `${API_BASE_URL}/api/v1/plugins/${encodeURIComponent(pluginKey)}/activate${qs}`,
    "POST",
    token,
    {},
    "Failed to activate plugin",
  );
};

export const deactivatePlugin = async (
  pluginKey: string,
  orgKey?: string,
  token?: string,
): Promise<import("@/types/plugin").PluginCatalogItem> => {
  const qs = orgKey ? `?orgKey=${encodeURIComponent(orgKey)}` : "";
  return mutateWithCorrelation<import("@/types/plugin").PluginCatalogItem>(
    `${API_BASE_URL}/api/v1/plugins/${encodeURIComponent(pluginKey)}/deactivate${qs}`,
    "POST",
    token,
    {},
    "Failed to deactivate plugin",
  );
};

export const getCapabilityCompatibility = async (
  token?: string,
): Promise<import("@/types/plugin").CapabilityCompatibilityEntry[]> => {
  const res = await fetchWithCorrelation(
    `${API_BASE_URL}/api/v1/capabilities/compatibility`,
    token,
    "Failed to fetch capability compatibility",
  );
  return (await res.json()) as import("@/types/plugin").CapabilityCompatibilityEntry[];
};

export const resolveCapabilityChain = async (
  payload: { capabilityKey: string; preferredRuntimeType?: string; requireVerifiedIsolation?: boolean },
  token?: string,
): Promise<import("@/types/plugin").CapabilityResolutionResult> => {
  return mutateWithCorrelation<import("@/types/plugin").CapabilityResolutionResult>(
    `${API_BASE_URL}/api/v1/capabilities/resolve`,
    "POST",
    token,
    payload,
    "Failed to resolve capability chain",
  );
};
