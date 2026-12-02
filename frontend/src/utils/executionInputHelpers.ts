import { sanitizeJsonPayload } from "./workflowDetailHelpers";

export const MAX_EXECUTION_INPUT_BYTES = 32_768;
export const MAX_EXECUTION_INPUT_DEPTH = 8;
export const MAX_EXECUTION_INPUT_ELEMENTS = 256;
export const MAX_EXECUTION_INPUT_KEY_LENGTH = 128;
export const MAX_EXECUTION_INPUT_STRING_LENGTH = 8_192;

const SECRET_PATTERN = /\{\{\s*secret\s*:/i;

function validateStructure(
  value: unknown,
  depth = 1,
  state = { elements: 0 },
): string | null {
  if (depth > MAX_EXECUTION_INPUT_DEPTH) {
    return `Execution input exceeds maximum nesting depth of ${MAX_EXECUTION_INPUT_DEPTH}.`;
  }
  state.elements += 1;
  if (state.elements > MAX_EXECUTION_INPUT_ELEMENTS) {
    return `Execution input exceeds maximum element count of ${MAX_EXECUTION_INPUT_ELEMENTS}.`;
  }
  if (typeof value === "string" && value.length > MAX_EXECUTION_INPUT_STRING_LENGTH) {
    return `Execution input string value exceeds maximum length of ${MAX_EXECUTION_INPUT_STRING_LENGTH}.`;
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      const err = validateStructure(item, depth + 1, state);
      if (err) return err;
    }
    return null;
  }
  if (value !== null && typeof value === "object") {
    for (const [k, val] of Object.entries(value as Record<string, unknown>)) {
      if (k.length > MAX_EXECUTION_INPUT_KEY_LENGTH) {
        return `Execution input key exceeds maximum length of ${MAX_EXECUTION_INPUT_KEY_LENGTH}.`;
      }
      const err = validateStructure(val, depth + 1, state);
      if (err) return err;
    }
  }
  return null;
}

export function validateAndParseExecutionInput(rawText: string): {
  valid: boolean;
  input?: Record<string, unknown>;
  error?: string;
} {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return { valid: true, input: undefined };
  }
  if (SECRET_PATTERN.test(trimmed)) {
    return {
      valid: false,
      error: "Execution input must not contain secret reference syntax ({{secret:...}}).",
    };
  }
  const byteLen = new TextEncoder().encode(trimmed).length;
  if (byteLen > MAX_EXECUTION_INPUT_BYTES) {
    return {
      valid: false,
      error: `Execution input exceeds maximum size of ${MAX_EXECUTION_INPUT_BYTES} bytes (${byteLen} bytes).`,
    };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return { valid: false, error: "Execution input must be valid JSON." };
  }
  if (parsed === null || Array.isArray(parsed) || typeof parsed !== "object") {
    return {
      valid: false,
      error: "Execution input must be a JSON object (e.g. {\"customerId\": 42}).",
    };
  }
  const structureErr = validateStructure(parsed);
  if (structureErr) {
    return {
      valid: false,
      error: structureErr,
    };
  }
  return { valid: true, input: parsed as Record<string, unknown> };
}

export function formatExecutionInputForDisplay(
  inputJson?: string | null,
): string | null {
  return sanitizeJsonPayload(inputJson)?.formatted ?? null;
}
