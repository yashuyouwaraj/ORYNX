"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import {
  ArrowRight,
  GitBranch,
  Info,
  KeyRound,
  LayoutTemplate,
  Play,
  Search,
  X,
} from "lucide-react";
import { useRouter } from "next/navigation";
import { useEffect, useMemo, useState, useSyncExternalStore } from "react";

import TemplateDagPreview from "@/components/templates/TemplateDagPreview";
import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { EmptyState } from "@/components/ui/StateViews";
import {
  TEMPLATE_CATEGORIES,
  WORKFLOW_TEMPLATES,
} from "@/data/workflowTemplates";
import { createWorkflow, getMyOrganizations } from "@/services/api";
import type { MyEnterpriseOrg } from "@/types/enterprise";
import type {
  TemplateCategory,
  TemplateSortKey,
  WorkflowTemplate,
} from "@/types/template";
import {
  formatOrgErrorMessage,
  resolveOrgSelectionState,
  validateOrgSelectionForCreate,
} from "@/utils/orgSelectionHelpers";
import {
  extractHttpStatus,
  sanitizeDisplayText,
} from "@/utils/organizationHelpers";
import { convertLocalDateTimeToUtcIso } from "@/utils/schedulingHelpers";
import {
  buildDraftFromTemplate,
  filterAndSortTemplates,
  serializeDraftToWorkflowPayload,
} from "@/utils/templateHelpers";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

const LOCAL_DATETIME_REGEX = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?$/;

export default function TemplatesCatalogView() {
  const router = useRouter();
  const [search, setSearch] = useState("");
  const [category, setCategory] = useState<TemplateCategory | "ALL">("ALL");
  const [sortBy, setSortBy] = useState<TemplateSortKey>("name_asc");
  const [selectedId, setSelectedId] = useState<string>(
    WORKFLOW_TEMPLATES[0]?.id ?? "",
  );

  // Create Workflow from Template dialog state
  const [createOpen, setCreateOpen] = useState(false);
  const [wfName, setWfName] = useState("");
  const [wfGoal, setWfGoal] = useState("");
  const [urlOverride, setUrlOverride] = useState("");
  const [timeoutOverride, setTimeoutOverride] = useState("");
  const [scheduledAt, setScheduledAt] = useState("");
  const [selectedOrgKey, setSelectedOrgKey] = useState("");
  const [myOrgs, setMyOrgs] = useState<MyEnterpriseOrg[]>([]);
  const [orgsLoading, setOrgsLoading] = useState(false);
  const [orgsError, setOrgsError] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!createOpen) return;
    const token = readAuthToken();
    let cancelled = false;
    if (!token) {
      void Promise.resolve().then(() => {
        if (!cancelled) setMyOrgs([]);
      });
      return () => {
        cancelled = true;
      };
    }
    void Promise.resolve().then(() => {
      if (cancelled) return;
      setOrgsLoading(true);
      setOrgsError(null);
      return getMyOrganizations(token)
        .then((orgs) => {
          if (cancelled) return;
          setMyOrgs(orgs);
          setSelectedOrgKey(
            (prev) => resolveOrgSelectionState(orgs, prev).selectedOrgKey,
          );
        })
        .catch((err) => {
          if (cancelled) return;
          setMyOrgs([]);
          setOrgsError(
            err instanceof Error ? err.message : "Failed to load organizations.",
          );
        })
        .finally(() => {
          if (!cancelled) setOrgsLoading(false);
        });
    });
    return () => {
      cancelled = true;
    };
  }, [createOpen]);

  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener("focus", onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener("focus", onStoreChange);
      };
    },
    () => readAuthToken() ?? "",
    () => "",
  );
  const hasAuthToken = Boolean(authToken);

  const filteredTemplates = useMemo(
    () => filterAndSortTemplates(WORKFLOW_TEMPLATES, search, category, sortBy),
    [search, category, sortBy],
  );

  const selectedTemplate: WorkflowTemplate | null = useMemo(() => {
    return (
      filteredTemplates.find((t) => t.id === selectedId) ??
      filteredTemplates[0] ??
      WORKFLOW_TEMPLATES.find((t) => t.id === selectedId) ??
      null
    );
  }, [filteredTemplates, selectedId]);

  const hasFilters =
    search.trim() !== "" || category !== "ALL" || sortBy !== "name_asc";

  const clearFilters = () => {
    setSearch("");
    setCategory("ALL");
    setSortBy("name_asc");
  };

  const openUseTemplateDialog = (tpl: WorkflowTemplate) => {
    setWfName(tpl.name);
    setWfGoal(tpl.draft.goal);
    const firstHttp = tpl.draft.nodes.find((n) => n.taskType === "HTTP_CALL");
    setUrlOverride(firstHttp?.config.url ?? "");
    setTimeoutOverride("");
    setScheduledAt("");
    setFormError(null);
    setCreateOpen(true);
  };

  const closeCreateDialog = () => {
    if (submitting) return;
    setCreateOpen(false);
    setFormError(null);
  };

  const handleCreateFromTemplate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!selectedTemplate || submitting) return;

    const token = readAuthToken();
    if (!token) {
      setFormError(
        "Authentication token required. Sign in before creating a workflow.",
      );
      return;
    }

    const trimmedSchedule = scheduledAt.trim();
    if (trimmedSchedule) {
      if (!LOCAL_DATETIME_REGEX.test(trimmedSchedule)) {
        setFormError(
          "Scheduled time must use YYYY-MM-DDTHH:mm or YYYY-MM-DDTHH:mm:ss format.",
        );
        return;
      }
      const parsedMs = Date.parse(trimmedSchedule);
      if (!Number.isFinite(parsedMs) || parsedMs <= Date.now()) {
        setFormError("Scheduled execution time must be in the future.");
        return;
      }
    }

    const built = buildDraftFromTemplate(selectedTemplate, {
      name: wfName,
      goal: wfGoal,
      primaryUrlOverride: urlOverride,
      timeoutOverrideMs: timeoutOverride,
      scheduledAt: trimmedSchedule,
    });
    if (built.error) {
      setFormError(built.error);
      return;
    }

    const normalizedSchedule = trimmedSchedule
      ? (convertLocalDateTimeToUtcIso(trimmedSchedule) ?? undefined)
      : undefined;
    if (trimmedSchedule && !normalizedSchedule) {
      setFormError("Invalid scheduled date/time.");
      return;
    }
    const orgErr = validateOrgSelectionForCreate(myOrgs, selectedOrgKey);
    if (orgErr) {
      setFormError(orgErr);
      return;
    }
    const basePayload = serializeDraftToWorkflowPayload(
      built.draft,
      normalizedSchedule,
    );
    // Template data can never override authoritative selected orgKey.
    const { orgKey: _ignoredTemplateOrgKey, ...safeBasePayload } = basePayload;
    void _ignoredTemplateOrgKey;
    const payload = selectedOrgKey
      ? { ...safeBasePayload, orgKey: selectedOrgKey }
      : safeBasePayload;

    setSubmitting(true);
    setFormError(null);
    try {
      const created = await createWorkflow(payload, token);
      setCreateOpen(false);
      setSelectedOrgKey("");
      router.push(`/workflows/${created.id}`);
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 401 || status === 403) {
        setFormError(
          formatOrgErrorMessage(
            err,
            "Access denied (403). Your account does not have permission to create workflows.",
          ),
        );
      } else {
        setFormError(
          sanitizeDisplayText(
            formatOrgErrorMessage(err, "Failed to create workflow from template."),
          ),
        );
      }
    } finally {
      setSubmitting(false);
    }
  };

  const selectedHasHttp = Boolean(
    selectedTemplate?.draft.nodes.some((n) => n.taskType === "HTTP_CALL"),
  );

  return (
    <div className="space-y-4">
      <PageHeader
        breadcrumbs={[{ label: "OrynX", href: "/" }, { label: "Templates" }]}
        title="Workflow Templates"
        subtitle="Curated DAG blueprints validated against OrynX task schemas and instantiated as standard workflows"
        actions={
          <span className="rounded border border-[#243656] bg-[#12203A] px-2.5 py-1 font-mono text-[11px] text-[#9FB1CA]">
            {filteredTemplates.length} / {WORKFLOW_TEMPLATES.length} templates
          </span>
        }
      />

      <div className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]">
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
        <p className="leading-relaxed">
          <span className="font-medium text-[#F1F5FA]">
            Frontend-curated blueprints:
          </span>{" "}
          Categories and templates are client-side definitions that instantiate
          standard workflows via{" "}
          <span className="font-mono text-[#F1F5FA]">
            POST /api/v1/workflows
          </span>
          . Secret values are never embedded; use{" "}
          <span className="font-mono text-[#F1F5FA]">{"{{secret:KEY}}"}</span>{" "}
          references stored in Tenant Secrets.
        </p>
      </div>

      {/* Filter & Search Bar */}
      <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#243656] bg-[#0C1628] p-3">
        <div className="relative min-w-[200px] flex-1">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#7489A8]" />
          <input
            type="text"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="Search templates by name, description, or tag…"
            aria-label="Search workflow templates"
            className="h-8 w-full rounded-md border border-[#243656] bg-[#12203A] pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
          />
        </div>

        <select
          aria-label="Filter templates by category"
          value={category}
          onChange={(e) =>
            setCategory(e.target.value as TemplateCategory | "ALL")
          }
          className="h-8 rounded-md border border-[#243656] bg-[#12203A] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="ALL">All categories</option>
          {TEMPLATE_CATEGORIES.map((cat) => (
            <option key={cat} value={cat}>
              {cat}
            </option>
          ))}
        </select>

        <select
          aria-label="Sort workflow templates"
          value={sortBy}
          onChange={(e) => setSortBy(e.target.value as TemplateSortKey)}
          className="h-8 rounded-md border border-[#243656] bg-[#12203A] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="name_asc">Name (A–Z)</option>
          <option value="tasks_asc">Tasks (fewest)</option>
          <option value="tasks_desc">Tasks (most)</option>
          <option value="complexity">Difficulty</option>
        </select>

        {hasFilters && (
          <Button
            variant="outlined"
            size="small"
            onClick={clearFilters}
            startIcon={<X className="h-3.5 w-3.5" />}
          >
            Clear
          </Button>
        )}
      </div>

      {/* Catalog + Preview Split Layout */}
      <div className="grid grid-cols-1 gap-4 lg:grid-cols-12">
        {/* Left: Template Cards */}
        <section className="space-y-2.5 lg:col-span-5">
          {filteredTemplates.length === 0 ? (
            <EmptyState
              title="No matching templates"
              description="Try adjusting your search query or category filter."
              action={
                <Button variant="outlined" size="small" onClick={clearFilters}>
                  Reset Filters
                </Button>
              }
            />
          ) : (
            filteredTemplates.map((tpl) => {
              const isSelected = selectedTemplate?.id === tpl.id;
              return (
                <button
                  key={tpl.id}
                  type="button"
                  onClick={() => setSelectedId(tpl.id)}
                  aria-pressed={isSelected}
                  className={`w-full rounded-lg border p-3.5 text-left transition-colors ${
                    isSelected
                      ? "border-[#F59E3F] bg-[#12203A]"
                      : "border-[#243656] bg-[#0C1628] hover:border-[#344D78] hover:bg-[#12203A]/60"
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <p className="truncate text-sm font-semibold text-[#F1F5FA]">
                        {tpl.name}
                      </p>
                      <p className="mt-0.5 text-[11px] text-[#F7B267]">
                        {tpl.category}
                      </p>
                    </div>
                    <span className="shrink-0 rounded border border-[#344D78] bg-[#182948] px-1.5 py-0.5 font-mono text-[10px] text-[#9FB1CA]">
                      {tpl.draft.nodes.length} tasks
                    </span>
                  </div>
                  <p className="mt-2 line-clamp-2 text-xs leading-relaxed text-[#9FB1CA]">
                    {tpl.description}
                  </p>
                  <div className="mt-2.5 flex flex-wrap items-center gap-1.5">
                    <span className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] text-[#E4B87A]">
                      {tpl.difficulty}
                    </span>
                    {tpl.tags.slice(0, 3).map((tag) => (
                      <span
                        key={tag}
                        className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] text-[#7489A8]"
                      >
                        #{tag}
                      </span>
                    ))}
                  </div>
                </button>
              );
            })
          )}
        </section>

        {/* Right: Template Detail & Read-Only DAG Preview */}
        <section className="lg:col-span-7">
          {selectedTemplate ? (
            <div className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
              <SectionHeader
                title={selectedTemplate.name}
                subtitle={`${selectedTemplate.category} · ${selectedTemplate.complexityLabel} · ${selectedTemplate.difficulty}`}
                actions={
                  <Button
                    variant="contained"
                    size="small"
                    startIcon={<Play className="h-3.5 w-3.5" />}
                    onClick={() => openUseTemplateDialog(selectedTemplate)}
                  >
                    Use Template
                  </Button>
                }
              />

              <p className="text-xs leading-relaxed text-[#9FB1CA]">
                {selectedTemplate.description}
              </p>

              {/* Read-Only React Flow DAG Preview */}
              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-[11px] text-[#7489A8]">
                  <span className="flex items-center gap-1.5 font-medium text-[#9FB1CA]">
                    <GitBranch className="h-3.5 w-3.5 text-[#F7B267]" />
                    Read-only DAG Preview
                  </span>
                  <span className="font-mono">
                    {selectedTemplate.draft.nodes.length} nodes ·{" "}
                    {selectedTemplate.draft.edges.length} edges
                  </span>
                </div>
                <TemplateDagPreview
                  key={selectedTemplate.id}
                  draft={selectedTemplate.draft}
                />
              </div>

              {/* Required Secrets (if any) */}
              {selectedTemplate.requiredSecrets.length > 0 && (
                <div className="flex items-start gap-2 rounded-md border border-[#D6A35D]/40 bg-[#D6A35D]/10 px-3 py-2 text-xs text-[#E4B87A]">
                  <KeyRound className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                  <div>
                    <span className="font-medium">Required Tenant Secrets: </span>
                    <span className="font-mono">
                      {selectedTemplate.requiredSecrets.join(", ")}
                    </span>
                  </div>
                </div>
              )}

              {/* Task Breakdown */}
              <div className="space-y-2">
                <p className="text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                  Task Structure
                </p>
                <div className="divide-y divide-[#243656]/70 rounded-md border border-[#243656] bg-[#12203A]">
                  {selectedTemplate.taskSummaries.map((task) => (
                    <div
                      key={task.taskKey}
                      className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 text-xs"
                    >
                      <div className="min-w-0">
                        <div className="flex items-center gap-2">
                          <span className="font-mono font-semibold text-[#F1F5FA]">
                            {task.taskKey}
                          </span>
                          <span className="rounded border border-[#344D78] bg-[#182948] px-1.5 py-0.5 font-mono text-[10px] text-[#F7B267]">
                            {task.taskType}
                          </span>
                        </div>
                        <p className="mt-0.5 text-[11px] text-[#9FB1CA]">
                          {task.description}
                        </p>
                      </div>
                      <span className="font-mono text-[10px] text-[#7489A8]">
                        {task.dependsOn.length > 0
                          ? `after: ${task.dependsOn.join(", ")}`
                          : "root task"}
                      </span>
                    </div>
                  ))}
                </div>
              </div>

              {/* Limitations */}
              <div className="space-y-1 border-t border-[#243656] pt-3">
                <p className="text-[11px] font-semibold uppercase tracking-wider text-[#7489A8]">
                  Limitations & Notes
                </p>
                <ul className="space-y-1 text-xs text-[#9FB1CA]">
                  {selectedTemplate.limitations.map((lim) => (
                    <li key={lim} className="flex items-start gap-1.5">
                      <span className="mt-1.5 h-1 w-1 shrink-0 rounded-full bg-[#D6A35D]" />
                      <span>{lim}</span>
                    </li>
                  ))}
                </ul>
              </div>
            </div>
          ) : (
            <EmptyState
              title="Select a template"
              description="Choose a workflow template from the catalog to preview its DAG and instantiate a workflow."
              icon={<LayoutTemplate className="h-4 w-4" />}
            />
          )}
        </section>
      </div>

      {/* Create Workflow From Template Dialog */}
      <Dialog
        open={createOpen}
        onClose={closeCreateDialog}
        maxWidth="sm"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleCreateFromTemplate(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between gap-2">
            <h2 className="text-sm font-semibold text-[#F1F5FA]">
              Create Workflow from Template
            </h2>
            <span className="font-mono text-[11px] text-[#F7B267]">
              {selectedTemplate?.id}
            </span>
          </div>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Instantiates a standard OrynX workflow validated against{" "}
            <span className="font-mono text-[#F1F5FA]">DagValidator</span>.
          </p>

          {!hasAuthToken && (
            <p className="mt-3 rounded border border-[#D6A35D]/45 bg-[#D6A35D]/10 px-3 py-2 text-xs text-[#E4B87A]">
              No active session token detected. Sign in before submitting.
            </p>
          )}

          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="tpl-wf-name"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Workflow Name
              </label>
              <input
                id="tpl-wf-name"
                type="text"
                value={wfName}
                onChange={(e) => setWfName(e.target.value)}
                placeholder="Enter workflow name"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>

            <div>
              <label
                htmlFor="tpl-wf-goal"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Workflow Goal / Description
              </label>
              <input
                id="tpl-wf-goal"
                type="text"
                value={wfGoal}
                onChange={(e) => setWfGoal(e.target.value)}
                placeholder="Describe workflow goal"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>

            {selectedHasHttp && (
              <div>
                <label
                  htmlFor="tpl-url-override"
                  className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
                >
                  Primary HTTP_CALL URL
                </label>
                <input
                  id="tpl-url-override"
                  type="url"
                  value={urlOverride}
                  onChange={(e) => setUrlOverride(e.target.value)}
                  placeholder="https://api.example.com/v1/endpoint"
                  className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                />
              </div>
            )}

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div>
                <label
                  htmlFor="tpl-timeout-override"
                  className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
                >
                  Task Timeout Override (ms, optional)
                </label>
                <input
                  id="tpl-timeout-override"
                  type="text"
                  inputMode="numeric"
                  value={timeoutOverride}
                  onChange={(e) => setTimeoutOverride(e.target.value)}
                  placeholder="100 - 300000"
                  className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                />
              </div>

              {selectedTemplate?.supportsSchedule && (
                <div>
                  <label
                    htmlFor="tpl-scheduled-at"
                    className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
                  >
                    Schedule At (your local time, stored in UTC — optional)
                  </label>
                  <input
                    id="tpl-scheduled-at"
                    type="datetime-local"
                    value={scheduledAt}
                    onChange={(e) => setScheduledAt(e.target.value)}
                    className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>
              )}
            </div>

            {myOrgs.length > 0 && (
              <div>
                <label
                  htmlFor="tpl-org-key"
                  className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
                >
                  Organization
                  {myOrgs.filter((o) => o.status === "ACTIVE").length > 1 ? " *" : ""}
                </label>
                <select
                  id="tpl-org-key"
                  value={selectedOrgKey}
                  onChange={(e) => setSelectedOrgKey(e.target.value)}
                  disabled={submitting || orgsLoading}
                  className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                >
                  <option value="">
                    {orgsLoading ? "Loading organizations..." : "Select organization..."}
                  </option>
                  {myOrgs.map((org) => (
                    <option
                      key={org.orgKey}
                      value={org.orgKey}
                      disabled={org.status !== "ACTIVE"}
                    >
                      {org.displayName} ({org.orgKey})
                      {org.status !== "ACTIVE" ? " — SUSPENDED" : ""}
                    </option>
                  ))}
                </select>
              </div>
            )}
            {orgsError && (
              <p className="text-xs text-[#E4B87A]">
                {sanitizeDisplayText(orgsError)}
              </p>
            )}

            {formError && (
              <p className="text-xs text-[#E4B87A]">{formError}</p>
            )}
          </div>

          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={closeCreateDialog}
              disabled={submitting}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={submitting}
              endIcon={<ArrowRight className="h-3.5 w-3.5" />}
            >
              {submitting ? "Creating…" : "Create Workflow"}
            </Button>
          </div>
        </form>
      </Dialog>
    </div>
  );
}
