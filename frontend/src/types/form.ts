export type FormFieldType = "text" | "number" | "boolean" | "email" | "select";

export interface FormFieldDefinition {
  name: string;
  label: string;
  type: FormFieldType;
  required: boolean;
  options?: string[] | null;
}

export interface CreateFormTriggerPayload {
  workflowId: number;
  formKey: string;
  name: string;
  description?: string;
  fields: FormFieldDefinition[];
}

export interface UpdateFormTriggerPayload {
  name?: string;
  description?: string;
  fields?: FormFieldDefinition[];
}

export interface FormTrigger {
  id: number;
  workflowId: number;
  formKey: string;
  name: string;
  description?: string | null;
  fields: FormFieldDefinition[];
  enabled: boolean;
  createdAt: number;
  updatedAt: number;
}

export interface PublicFormMetadata {
  formKey: string;
  name: string;
  description?: string | null;
  fields: FormFieldDefinition[];
}

export type FormSubmissionStatus =
  | "PENDING"
  | "CLAIMED"
  | "RETRY_WAIT"
  | "DISPATCHED"
  | "FAILED"
  | "DUPLICATE";

export interface FormSubmission {
  id: number;
  formTriggerId: number;
  submissionKey: string;
  status: FormSubmissionStatus;
  attemptCount: number;
  executionId?: number | null;
  failureReason?: string | null;
  submittedAt: number;
}

export interface FormSubmitResponse {
  formKey: string;
  submissionKey: string;
  status: FormSubmissionStatus;
  executionId?: number | null;
  duplicate: boolean;
}

export interface FormTriggerTestIssue {
  field: string | null;
  message: string;
}

export interface FormTriggerTestResponse {
  triggerId: number;
  formKey: string;
  triggerEnabled: boolean;
  valid: boolean;
  normalizedValues: Record<string, unknown> | null;
  fieldCount: number;
  issues: FormTriggerTestIssue[];
}
