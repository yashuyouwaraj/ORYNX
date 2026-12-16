import type {
  DesignerDraft,
  ValidationIssue,
  ValidationReport,
} from "./types";

const SETUP_ISSUE_CODES = new Set([
  "WORKFLOW_NAME_REQUIRED",
  "WORKFLOW_GOAL_REQUIRED",
  "EMPTY_DAG",
]);

export type SetupInvalidTarget = "name" | "goal" | "task" | "node" | null;

export interface WorkflowSetupSummary {
  hasName: boolean;
  hasGoal: boolean;
  hasTask: boolean;
  otherIssues: ValidationIssue[];
  blockingCount: number;
  summaryLabel: string;
  firstInvalidTarget: SetupInvalidTarget;
}

export function summarizeWorkflowSetup(
  draft: DesignerDraft,
  validation: ValidationReport,
): WorkflowSetupSummary {
  const hasName = draft.name.trim().length > 0;
  const hasGoal = draft.goal.trim().length > 0;
  const hasTask = draft.nodes.length > 0;

  const otherIssues = validation.issues.filter(
    (issue) => !SETUP_ISSUE_CODES.has(issue.code),
  );

  const blockingCount = validation.errorCount;
  const summaryLabel = validation.valid
    ? "Your workflow is ready"
    : `${blockingCount} item${blockingCount === 1 ? "" : "s"} to resolve`;

  let firstInvalidTarget: SetupInvalidTarget = null;
  if (!hasName) {
    firstInvalidTarget = "name";
  } else if (!hasGoal) {
    firstInvalidTarget = "goal";
  } else if (!hasTask) {
    firstInvalidTarget = "task";
  } else if (otherIssues.some((i) => i.severity === "error")) {
    firstInvalidTarget = "node";
  }

  return {
    hasName,
    hasGoal,
    hasTask,
    otherIssues,
    blockingCount,
    summaryLabel,
    firstInvalidTarget,
  };
}
