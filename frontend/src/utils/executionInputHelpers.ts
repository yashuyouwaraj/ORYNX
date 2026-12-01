export const MAX_EXECUTION_INPUT_BYTES = 32_768;
export const MAX_EXECUTION_INPUT_DEPTH = 8;

const SECRET_PATTERN = /\{\{\s*secret\s*:/i;

function computeDepth(value: unknown, depth = 1): number {
  if (depth > MAX_EXECUTION_INPUT_DEPTH) {
    return depth;
  }
  if (Array.isArray(value)) {
    let max = depth;
    for (const item of value) {
      max = Math.max(max, computeDepth(item, depth + 1));
    }
    return max;
  }
  if (value !== null && typeof value === "object") {
    let max = depth;
    for (const val of Object.values(value as Record<string, unknown>)) {
      max = Math.max(max, computeDepth(val, depth + 1));
    }
    return max;
  }
  return depth;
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
  if (computeDepth(parsed) > MAX_EXECUTION_INPUT_DEPTH) {
    return {
      valid: false,
      error: `Execution input exceeds maximum nesting depth of ${MAX_EXECUTION_INPUT_DEPTH}.`,
    };
  }
  return { valid: true, input: parsed as Record<string, unknown> };
}

export function formatExecutionInputForDisplay(
  inputJson?: string | null,
): string | null {
  if (!inputJson || inputJson.trim() === "") return null;
  try {
    const parsed = JSON.parse(inputJson) as unknown;
    return JSON.stringify(parsed, null, 2);
  } catch {
    return inputJson;
  }
}
