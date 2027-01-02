export const MAX_ARTIFACT_UPLOAD_BYTES = 10 * 1024 * 1024;

export const ALLOWED_ARTIFACT_CONTENT_TYPES = [
  "text/plain",
  "text/csv",
  "text/markdown",
  "text/html",
  "application/json",
  "application/xml",
  "application/pdf",
  "application/octet-stream",
  "application/zip",
  "image/png",
  "image/jpeg",
  "image/webp",
  "image/svg+xml",
] as const;

const SAFE_FILENAME_RE = /^[a-zA-Z0-9][a-zA-Z0-9._ -]{0,199}$/;

export function validateArtifactFileName(name: string): string | null {
  const trimmed = name.trim();
  if (!trimmed) return "File name is required.";
  if (trimmed.includes("..") || trimmed.includes("/") || trimmed.includes("\\")) {
    return "Path traversal characters are not allowed in file names.";
  }
  if (!SAFE_FILENAME_RE.test(trimmed)) {
    return "File name must start with alphanumeric and contain only safe characters (max 200).";
  }
  return null;
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return "0 B";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function isPreviewableContentType(contentType: string): boolean {
  const normalized = contentType.split(";")[0].trim().toLowerCase();
  return (
    normalized.startsWith("text/") ||
    normalized === "application/json" ||
    normalized === "application/xml"
  );
}

export function runtimeStatusLabel(status: string, isolationVerified: boolean): string {
  if (status === "AVAILABLE") {
    return isolationVerified ? "Available (Verified)" : "Available (Unverified)";
  }
  if (status === "CONTRACT_ONLY") return "Contract Only";
  if (status === "DEGRADED") return "Degraded";
  return "Disabled";
}
