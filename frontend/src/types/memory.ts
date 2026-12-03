export type MemoryScope = "ORG" | "WORKFLOW" | "AGENT" | "EXECUTION";

export interface MemoryEntry {
  id: number;
  scope: MemoryScope;
  scopeKey: string;
  memoryKey: string;
  value: unknown;
  tags: string[];
  sourceAgentKey?: string | null;
  sourceExecutionId?: number | null;
  expiresAt?: number | null;
  version: number;
  createdAt: number;
  updatedAt: number;
}

export interface UpsertMemoryPayload {
  scope: MemoryScope;
  scopeKey?: string;
  memoryKey: string;
  value: unknown;
  tags?: string[];
  sourceAgentKey?: string;
  sourceExecutionId?: number;
  ttlSeconds?: number;
  expiresAt?: number;
  expectedVersion?: number;
}

export interface MemoryListQuery {
  scope?: MemoryScope;
  scopeKey?: string;
  tag?: string;
  sourceAgentKey?: string;
  keyPrefix?: string;
  page?: number;
  size?: number;
}
