import type {
  CreateFormTriggerPayload,
  FormFieldDefinition,
  FormFieldType,
} from "../../types/form";

const FORM_KEY_REGEX = /^[a-z0-9][a-z0-9_-]{2,63}$/;
const FIELD_NAME_REGEX = /^[a-zA-Z][a-zA-Z0-9_.-]{0,63}$/;
const SUBMISSION_KEY_REGEX = /^[A-Za-z0-9._:/-]{1,96}$/;
const EMAIL_REGEX = /^[^@\s]+@[^@\s]+\.[^@\s]+$/;

const SUPPORTED_FIELD_TYPES: ReadonlySet<string> = new Set([
  "text",
  "number",
  "boolean",
  "email",
  "select",
]);

export const MAX_FORM_TEXT_LENGTH = 4_000;

const PUBLIC_FORM_PATH_PREFIX = "/forms/public/";

export function buildPublicFormPath(formKey: string): string {
  return `${PUBLIC_FORM_PATH_PREFIX}${encodeURIComponent(formKey.trim())}`;
}

export function buildPublicFormUrl(formKey: string, origin?: string): string {
  const path = buildPublicFormPath(formKey);
  if (origin) {
    return `${origin.replace(/\/+$/, "")}${path}`;
  }
  if (typeof window !== "undefined" && window.location?.origin) {
    return `${window.location.origin}${path}`;
  }
  return path;
}

export function isPublicFormPath(pathname: string): boolean {
  if (!pathname.startsWith(PUBLIC_FORM_PATH_PREFIX)) {
    return false;
  }
  const formKey = pathname.slice(PUBLIC_FORM_PATH_PREFIX.length);
  return formKey.trim().length > 0 && !formKey.includes("/");
}

export function generateFormIdempotencyKey(): string {
  const randomUuid =
    typeof globalThis.crypto !== "undefined" &&
    typeof globalThis.crypto.randomUUID === "function"
      ? globalThis.crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
  const key = `form-${randomUuid}`;
  return key.slice(0, 96);
}

export function isValidSubmissionKey(key: string): boolean {
  return SUBMISSION_KEY_REGEX.test(key.trim());
}

export interface CreateFormTriggerFieldDraft {
  name: string;
  label: string;
  type: string;
  required: boolean;
  optionsText?: string;
}

export interface CreateFormTriggerInput {
  workflowId: string;
  formKey: string;
  name: string;
  description?: string;
  fields: CreateFormTriggerFieldDraft[];
}

export type CreateFormTriggerFieldErrorKey =
  | "formKey"
  | "name"
  | "description"
  | "fields"
  | `fields.${number}.name`
  | `fields.${number}.label`
  | `fields.${number}.type`
  | `fields.${number}.options`;
export type CreateFormTriggerFieldErrors = Partial<Record<CreateFormTriggerFieldErrorKey, string>>;

export type CreateFormTriggerValidationResult =
  | { ok: true; payload: CreateFormTriggerPayload }
  | { ok: false; error: string };

export type CreateFormTriggerFieldsValidationResult =
  | { ok: true; payload: CreateFormTriggerPayload }
  | { ok: false; error: string; fieldErrors: CreateFormTriggerFieldErrors };

export function validateCreateFormTriggerFields(
  input: CreateFormTriggerInput,
): CreateFormTriggerFieldsValidationResult {
  const fieldErrors: CreateFormTriggerFieldErrors = {};
  let error: string | null = null;
  const addFieldError = (field: CreateFormTriggerFieldErrorKey, message: string) => {
    fieldErrors[field] = message;
    if (error === null) error = message;
  };

  const workflowId = Number(input.workflowId);
  if (!Number.isInteger(workflowId) || workflowId <= 0) {
    return { ok: false, error: "Select a valid target workflow.", fieldErrors };
  }

  const formKey = input.formKey.trim().toLowerCase();
  if (!FORM_KEY_REGEX.test(formKey)) {
    addFieldError(
      "formKey",
      "Form key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
    );
  }

  const name = input.name.trim();
  if (!name || name.length > 120) {
    addFieldError("name", "Name is required (max 120 characters).");
  }

  const description = input.description?.trim() ?? "";
  if (description.length > 500) {
    addFieldError("description", "Description must not exceed 500 characters.");
  }

  if (!Array.isArray(input.fields) || input.fields.length === 0) {
    addFieldError("fields", "Add at least one form field.");
    return { ok: false, error: error ?? "Add at least one form field.", fieldErrors };
  }
  if (input.fields.length > 50) {
    addFieldError("fields", "Form cannot exceed 50 fields.");
    return { ok: false, error: error ?? "Form cannot exceed 50 fields.", fieldErrors };
  }

  const seenNames = new Set<string>();
  const normalizedFields: FormFieldDefinition[] = [];

  for (const [index, field] of input.fields.entries()) {
    const fieldName = field.name.trim();
    if (!FIELD_NAME_REGEX.test(fieldName)) {
      addFieldError(
        `fields.${index}.name`,
        `Invalid field name "${fieldName}". Start with a letter and use letters, digits, ., _, or -.`,
      );
    } else if (seenNames.has(fieldName)) {
      addFieldError(`fields.${index}.name`, `Duplicate field name "${fieldName}".`);
    } else {
      seenNames.add(fieldName);
    }

    const label = field.label.trim();
    if (!label || label.length > 120) {
      addFieldError(
        `fields.${index}.label`,
        `Field "${fieldName}" label must be 1-120 characters.`,
      );
    }

    const type = field.type.trim().toLowerCase();
    if (!SUPPORTED_FIELD_TYPES.has(type)) {
      addFieldError(
        `fields.${index}.type`,
        `Unsupported field type "${field.type}" for "${fieldName}".`,
      );
    }

    let options: string[] | undefined;
    if (type === "select") {
      const parsedOptions = (field.optionsText ?? "")
        .split(",")
        .map((opt) => opt.trim())
        .filter((opt) => opt.length > 0);
      if (parsedOptions.length === 0 || parsedOptions.length > 50) {
        addFieldError(
          `fields.${index}.options`,
          `Select field "${fieldName}" must include 1-50 comma-separated options.`,
        );
      } else {
        const oversizedOption = parsedOptions.find((opt) => opt.length > 120);
        if (oversizedOption) {
          addFieldError(
            `fields.${index}.options`,
            `Option "${oversizedOption}" in "${fieldName}" exceeds 120 characters.`,
          );
        }
      }
      options = parsedOptions;
    }

    normalizedFields.push({
      name: fieldName,
      label,
      type: type as FormFieldType,
      required: Boolean(field.required),
      ...(options ? { options } : {}),
    });
  }

  if (error !== null) return { ok: false, error, fieldErrors };

  return {
    ok: true,
    payload: {
      workflowId,
      formKey,
      name,
      ...(description ? { description } : {}),
      fields: normalizedFields,
    },
  };
}

export function validateCreateFormTriggerForm(
  input: CreateFormTriggerInput,
): CreateFormTriggerValidationResult {
  const result = validateCreateFormTriggerFields(input);
  return result.ok ? result : { ok: false, error: result.error };
}

export type PublicFormValidationResult =
  | { ok: true; payload: Record<string, unknown> }
  | { ok: false; fieldErrors: Record<string, string>; summary: string };

export function validatePublicFormSubmission(
  fields: FormFieldDefinition[],
  values: Record<string, unknown>,
): PublicFormValidationResult {
  const fieldErrors: Record<string, string> = {};
  const payload: Record<string, unknown> = {};

  for (const field of fields) {
    const raw = values[field.name];
    switch (field.type) {
      case "text": {
        const str = typeof raw === "string" ? raw.trim() : "";
        if (!str) {
          if (field.required) {
            fieldErrors[field.name] = `${field.label} is required.`;
          }
          break;
        }
        if (str.length > MAX_FORM_TEXT_LENGTH) {
          fieldErrors[field.name] =
            `${field.label} must not exceed ${MAX_FORM_TEXT_LENGTH} characters.`;
          break;
        }
        payload[field.name] = str;
        break;
      }
      case "email": {
        const str = typeof raw === "string" ? raw.trim() : "";
        if (!str) {
          if (field.required) {
            fieldErrors[field.name] = `${field.label} is required.`;
          }
          break;
        }
        if (str.length > 254 || !EMAIL_REGEX.test(str)) {
          fieldErrors[field.name] = `${field.label} must be a valid email address.`;
          break;
        }
        payload[field.name] = str;
        break;
      }
      case "number": {
        if (raw === undefined || raw === null || raw === "") {
          if (field.required) {
            fieldErrors[field.name] = `${field.label} is required.`;
          }
          break;
        }
        const num = typeof raw === "number" ? raw : Number(String(raw).trim());
        if (!Number.isFinite(num)) {
          fieldErrors[field.name] = `${field.label} must be a valid number.`;
          break;
        }
        payload[field.name] = num;
        break;
      }
      case "boolean": {
        if (raw === undefined || raw === null) {
          if (field.required) {
            fieldErrors[field.name] = `${field.label} is required.`;
          }
          break;
        }
        if (typeof raw !== "boolean") {
          fieldErrors[field.name] = `${field.label} must be true or false.`;
          break;
        }
        payload[field.name] = raw;
        break;
      }
      case "select": {
        const str = typeof raw === "string" ? raw.trim() : "";
        if (!str) {
          if (field.required) {
            fieldErrors[field.name] = `${field.label} is required.`;
          }
          break;
        }
        const allowed = field.options ?? [];
        if (!allowed.includes(str)) {
          fieldErrors[field.name] = `${field.label} must be an allowed option.`;
          break;
        }
        payload[field.name] = str;
        break;
      }
    }
  }

  const errorKeys = Object.keys(fieldErrors);
  if (errorKeys.length > 0) {
    return {
      ok: false,
      fieldErrors,
      summary: fieldErrors[errorKeys[0]],
    };
  }

  return { ok: true, payload };
}
