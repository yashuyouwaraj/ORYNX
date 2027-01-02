export type RuntimeType = "PYTHON" | "BROWSER" | "DOCKER" | "TERMINAL";
export type RuntimeStatus = "AVAILABLE" | "DISABLED" | "DEGRADED" | "CONTRACT_ONLY";

export interface RuntimeDescriptor {
  runtimeId: string;
  runtimeType: RuntimeType;
  version: string;
  status: RuntimeStatus;
  enabled: boolean;
  isolationVerified: boolean;
  capabilities: string[];
  description: string;
  maxTimeoutMs: number;
  maxMemoryMb: number;
  networkDefaultDisabled: boolean;
}
