import type {
  CreateWorkflowPayload,
  CreateWorkflowTaskPayload,
  DesignerDraft,
} from "@/lib/designer/types";
import {
  DAG_BOUNDS,
  tryParseJsonObject,
  validateDesignerDraft,
} from "@/lib/designer/validation";
import type {
  TemplateCategory,
  TemplateCustomizationInput,
  TemplateDifficulty,
  TemplateSortKey,
  WorkflowTemplate,
} from "@/types/template";

const DIFFICULTY_RANK: Record<TemplateDifficulty, number> = {
  Beginner: 1,
  Intermediate: 2,
  Advanced: 3,
};

export function filterAndSortTemplates(
  templates: WorkflowTemplate[],
  search: string,
  category: TemplateCategory | "ALL",
  sortBy: TemplateSortKey,
): WorkflowTemplate[] {
  const q = search.trim().toLowerCase();
  const filtered = templates.filter((tpl) => {
    if (category !== "ALL" && tpl.category !== category) return false;
    if (!q) return true;
    return (
      tpl.name.toLowerCase().includes(q) ||
      tpl.description.toLowerCase().includes(q) ||
      tpl.category.toLowerCase().includes(q) ||
      tpl.tags.some((tag) => tag.toLowerCase().includes(q))
    );
  });

  filtered.sort((a, b) => {
    if (sortBy === "tasks_asc") {
      if (a.draft.nodes.length !== b.draft.nodes.length) {
        return a.draft.nodes.length - b.draft.nodes.length;
      }
      return a.name.localeCompare(b.name);
    }
    if (sortBy === "tasks_desc") {
      if (a.draft.nodes.length !== b.draft.nodes.length) {
        return b.draft.nodes.length - a.draft.nodes.length;
      }
      return a.name.localeCompare(b.name);
    }
    if (sortBy === "complexity") {
      const diff = DIFFICULTY_RANK[a.difficulty] - DIFFICULTY_RANK[b.difficulty];
      if (diff !== 0) return diff;
      return a.name.localeCompare(b.name);
    }
    return a.name.localeCompare(b.name);
  });

  return filtered;
}

export function buildDraftFromTemplate(
  template: WorkflowTemplate,
  input: TemplateCustomizationInput,
): { draft: DesignerDraft; error?: string } {
  const trimmedName = input.name.trim();
  const trimmedGoal = input.goal.trim();
  if (!trimmedName) {
    return { draft: template.draft, error: "Workflow name is required." };
  }
  if (!trimmedGoal) {
    return { draft: template.draft, error: "Workflow goal is required." };
  }

  let timeoutMsOverride: number | null = null;
  if (input.timeoutOverrideMs && input.timeoutOverrideMs.trim() !== "") {
    if (!/^\d+$/.test(input.timeoutOverrideMs.trim())) {
      return {
        draft: template.draft,
        error: "Timeout override must be a positive integer (ms).",
      };
    }
    const parsedTimeout = Number(input.timeoutOverrideMs.trim());
    if (
      parsedTimeout < DAG_BOUNDS.MIN_TIMEOUT_MS ||
      parsedTimeout > DAG_BOUNDS.MAX_TIMEOUT_MS
    ) {
      return {
        draft: template.draft,
        error: `Timeout override must be between ${DAG_BOUNDS.MIN_TIMEOUT_MS} and ${DAG_BOUNDS.MAX_TIMEOUT_MS} ms.`,
      };
    }
    timeoutMsOverride = parsedTimeout;
  }

  const urlOverride = input.primaryUrlOverride?.trim();
  let appliedUrlOverride = false;

  const nodes = template.draft.nodes.map((node) => {
    const nextConfig = { ...node.config };
    if (urlOverride && node.taskType === "HTTP_CALL" && !appliedUrlOverride) {
      nextConfig.url = urlOverride;
      appliedUrlOverride = true;
    }
    return {
      ...node,
      position: { ...node.position },
      retryPolicy: { ...node.retryPolicy },
      config: nextConfig,
      timeoutMs: timeoutMsOverride ?? node.timeoutMs,
    };
  });

  const draft: DesignerDraft = {
    name: trimmedName,
    goal: trimmedGoal,
    nodes,
    edges: template.draft.edges.map((e) => ({ ...e })),
  };

  const report = validateDesignerDraft(draft);
  if (!report.valid) {
    const firstErr = report.issues.find((i) => i.severity === "error");
    return {
      draft,
      error: firstErr?.message ?? "Template draft failed DAG validation.",
    };
  }

  return { draft };
}

export function serializeDraftToWorkflowPayload(
  draft: DesignerDraft,
  scheduledAt?: string,
): CreateWorkflowPayload {
  const keyById = new Map(draft.nodes.map((n) => [n.id, n.taskKey.trim()]));

  const tasks: CreateWorkflowTaskPayload[] = draft.nodes.map((node) => {
    const dependsOn = draft.edges
      .filter((e) => e.target === node.id)
      .map((e) => keyById.get(e.source))
      .filter((k): k is string => Boolean(k));

    let config: Record<string, unknown> | undefined;
    if (node.taskType === "HTTP_CALL") {
      const httpCfg: Record<string, unknown> = {
        method: node.config.method ?? "GET",
        url: node.config.url?.trim() ?? "",
      };
      const headersParsed = tryParseJsonObject(node.config.headersJson);
      if (headersParsed.ok && headersParsed.value) {
        httpCfg.headers = headersParsed.value;
      }
      if (node.config.bodyText && node.config.bodyText.trim() !== "") {
        httpCfg.body = node.config.bodyText;
      }
      config = httpCfg;
    } else {
      const parsed = tryParseJsonObject(node.config.rawConfigJson);
      if (parsed.ok && parsed.value) {
        config = parsed.value;
      }
    }

    const whenParsed = tryParseJsonObject(node.whenJson);
    const when = whenParsed.ok && whenParsed.value ? whenParsed.value : undefined;

    return {
      taskKey: node.taskKey.trim(),
      name: node.name.trim(),
      taskType: node.taskType,
      dependsOn,
      ...(config ? { config } : {}),
      ...(when ? { when } : {}),
      joinPolicy: node.joinPolicy,
      timeoutMs: node.timeoutMs,
      maxRetries: node.maxRetries,
      retryPolicy: node.retryPolicy,
    };
  });

  return {
    name: draft.name.trim(),
    goal: draft.goal.trim(),
    ...(scheduledAt && scheduledAt.trim() !== ""
      ? { scheduledAt: scheduledAt.trim() }
      : {}),
    tasks,
  };
}
