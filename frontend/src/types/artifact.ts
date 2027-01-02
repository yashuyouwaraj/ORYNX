export interface ArtifactMetadata {
  artifactId: string;
  orgRefId: number | null;
  missionId: string | null;
  workflowId: number | null;
  executionId: number | null;
  taskKey: string | null;
  fileName: string;
  contentType: string;
  sizeBytes: number;
  sha256Hex: string;
  storageBackend: "LOCAL" | "MINIO" | string;
  retentionDays: number;
  expiresAt: number | null;
  metadataJson: string | null;
  createdAt: number;
  updatedAt: number;
}

export interface UploadArtifactJsonPayload {
  orgKey?: string;
  missionId?: string;
  workflowId?: number;
  executionId?: number;
  taskKey?: string;
  fileName: string;
  contentType: string;
  contentText?: string;
  contentBase64?: string;
  retentionDays?: number;
  metadataJson?: string;
}
