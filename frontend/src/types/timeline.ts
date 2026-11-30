export type TimelineCategory = "WORKFLOW" | "TASK" | "EXECUTION" | "CONTROL" | "ADMIN";

export type TimelineOutcome =
  | "SUCCESS"
  | "FAILURE"
  | "RETRY"
  | "CANCELLED"
  | "WARNING"
  | "INFO";

export interface TimelineEvent {
  id?: number;
  eventId?: string;
  workflowId?: number;
  taskId?: number;
  executionId?: number;
  taskName?: string | null;
  status: string;
  timestamp: number;
  eventType?: string;
  eventCategory?: TimelineCategory | string;
  sourceService?: string;
  actorType?: string;
  actorId?: string;
  previousState?: string | null;
  newState?: string | null;
  outcome?: TimelineOutcome | string;
  correlationId?: string | null;
  causationId?: string | null;
  generation?: number | null;
  attemptNumber?: number | null;
  errorCode?: string | null;
  message?: string | null;
  metadataJson?: string | null;
  traceId?: string | null;
  spanId?: string | null;
  schemaVersion?: number;
}

export interface TimelineCursorPage {
  content: TimelineEvent[];
  size: number;
  hasMore: boolean;
  nextCursorTs: number | null;
  nextCursorId: number | null;
}

export interface TimelineQueryFilters {
  taskId?: number;
  executionId?: number;
  eventType?: string;
  category?: string;
  outcome?: string;
  cursorTs?: number;
  cursorId?: number;
  size?: number;
}
