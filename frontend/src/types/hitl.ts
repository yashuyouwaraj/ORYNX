export type HumanWaitType = "APPROVAL" | "SIGNAL";

export type HumanWaitStatus =
  | "PENDING"
  | "APPROVED"
  | "REJECTED"
  | "SIGNALLED"
  | "CANCELLED"
  | "TIMED_OUT";

export type ResumeDispatchStatus = "NOT_REQUIRED" | "DISPATCHED" | "FAILED";

export type ApprovalDecision = "APPROVE" | "REJECT";

export interface HumanWait {
  id: number;
  userId: number;
  workflowId: number;
  executionId: number;
  taskKey?: string | null;
  waitType: HumanWaitType;
  prompt: string;
  expectedSignalName?: string | null;
  status: HumanWaitStatus;
  decisionPayloadJson?: string | null;
  decisionComment?: string | null;
  respondedByUserId?: number | null;
  respondedByEmail?: string | null;
  respondedAt?: number | null;
  expiresAt?: number | null;
  resumeDispatchStatus: ResumeDispatchStatus;
  resumeFailureReason?: string | null;
  createdAt: number;
  updatedAt: number;
}

export interface HumanWaitListQuery {
  status?: HumanWaitStatus;
  executionId?: number;
  page?: number;
  size?: number;
}

export interface RespondHumanWaitPayload {
  executionId?: number;
  decision?: ApprovalDecision;
  signalName?: string;
  comment?: string;
  payload?: Record<string, unknown>;
}
