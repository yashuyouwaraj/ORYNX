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

export function buildPublicFormPath(formKey: string): string {
  return `/forms/public/${encodeURIComponent(formKey)}`;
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
  return pathname.startsWith("/forms/public/");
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

export type CreateFormTriggerValidationResult =
  | { ok: true; payload: CreateFormTriggerPayload }
  | { ok: false; error: string };

export function validateCreateFormTriggerForm(
  input: CreateFormTriggerInput,
): CreateFormTriggerValidationResult {
  const workflowId = Number(input.workflowId);
  if (!Number.isInteger(workflowId) || workflowId <= 0) {
    return { ok: false, error: "Select a valid target workflow." };
  }

  const formKey = input.formKey.trim().toLowerCase();
  if (!FORM_KEY_REGEX.test(formKey)) {
    return {
      ok: false,
      error:
        "Form key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
    };
  }

  const name = input.name.trim();
  if (!name || name.length > 120) {
    return { ok: false, error: "Name is required (max 120 characters)." };
  }

  const description = input.description?.trim() ?? "";
  if (description.length > 500) {
    return { ok: false, error: "Description must not exceed 500 characters." };
  }

  if (!Array.isArray(input.fields) || input.fields.length === 0) {
    return { ok: false, error: "Add at least one form field." };
  }
  if (input.fields.length > 50) {
    return { ok: false, error: "Form cannot exceed 50 fields." };
  }

  const seenNames = new Set<string>();
  const normalizedFields: FormFieldDefinition[] = [];

  for (const field of input.fields) {
    const fieldName = field.name.trim();
    if (!FIELD_NAME_REGEX.test(fieldName)) {
      return {
        ok: false,
        error: `Invalid field name "${fieldName}". Start with a letter and use letters, digits, ., _, or -.`,
      };
    }
    if (seenNames.has(fieldName)) {
      return { ok: false, error: `Duplicate field name "${fieldName}".` };
    }
    seenNames.add(fieldName);

    const label = field.label.trim();
    if (!label || label.length > 120) {
      return {
        ok: false,
        error: `Field "${fieldName}" label must be 1-120 characters.`,
      };
    }

    const type = field.type.trim().toLowerCase();
    if (!SUPPORTED_FIELD_TYPES.has(type)) {
      return {
        ok: false,
        error: `Unsupported field type "${field.type}" for "${fieldName}".`,
      };
    }

    let options: string[] | undefined;
    if (type === "select") {
      const parsedOptions = (field.optionsText ?? "")
        .split(",")
        .map((opt) => opt.trim())
        .filter((opt) => opt.length > 0);
      if (parsedOptions.length === 0 || parsedOptions.length > 50) {
        return {
          ok: false,
          error: `Select field "${fieldName}" must include 1-50 comma-separated options.`,
        };
      }
      for (const opt of parsedOptions) {
        if (opt.length > 120) {
          return {
            ok: false,
            error: `Option "${opt}" in "${fieldName}" exceeds 120 characters.`,
          };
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
