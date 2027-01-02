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

export interface SemanticSearchRequest {
  query: string;
  orgRefId?: number | null;
  scope?: MemoryScope;
  scopeKey?: string;
  missionId?: string;
  sourceAgentKey?: string;
  tags?: string[];
  topK?: number;
  minScore?: number;
  hybridRanking?: boolean;
}

export interface SemanticSearchResultItem {
  memoryId: number;
  scope: MemoryScope;
  scopeKey: string;
  memoryKey: string;
  orgRefId?: number | null;
  sourceAgentKey?: string | null;
  sourceExecutionId?: number | null;
  tags: string[];
  value: Record<string, unknown>;
  vectorScore: number;
  finalScore: number;
  embeddingModel?: string | null;
  updatedAt?: number | null;
  expiresAt?: number | null;
}

export interface SemanticSearchResponse {
  semanticAvailable: boolean;
  embeddingProvider: string;
  embeddingModel: string;
  hybridRanking: boolean;
  totalCandidates: number;
  results: SemanticSearchResultItem[];
  message?: string | null;
}

export interface SemanticIndexStatus {
  semanticEnabled: boolean;
  embeddingProviderAvailable: boolean;
  embeddingProvider: string;
  embeddingModel: string;
  vectorDimensions: number;
  qdrantHealthy: boolean;
  collectionName: string;
  outboxPending: number;
  outboxProcessing: number;
  outboxFailed: number;
  outboxCompleted: number;
}
