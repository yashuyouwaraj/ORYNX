"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Drawer from "@mui/material/Drawer";
import {
  AlertCircle,
  CalendarClock,
  Check,
  CheckCircle2,
  ClipboardList,
  Copy,
  ExternalLink,
  Play,
  Plus,
  Power,
  RefreshCw,
  Save,
  Trash2,
  Webhook,
  X,
} from "lucide-react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent } from "react";

import { StatusBadge } from "@/components/ui/StatusBadge";
import HttpSyncTriggerPanel from "@/components/designer/HttpSyncTriggerPanel";
import { getActiveAuthToken, getStoredAuthToken } from "@/lib/auth/session";
import type { WorkflowTriggerMode } from "@/lib/designer/types";
import {
  buildWebhookEndpointUrl,
  createScheduleTriggerForm,
  DEFAULT_FORM_FIELD,
  formatTriggerTime,
  hasTriggerDraftChanges,
  isUpdateSchedulePayload,
  reconcileTriggerSelection,
  scheduleToTriggerForm,
  summarizeWorkflowTriggers,
  toUpdateSchedulePayload,
  validateScheduleTriggerFields,
} from "@/lib/designer/triggerConfiguration";
import {
  buildPublicFormPath,
  buildPublicFormUrl,
  validateCreateFormTriggerFields,
  type CreateFormTriggerInput,
} from "@/lib/forms/helpers";
import {
  validateCreateWebhookTriggerFields,
  type CreateWebhookTriggerFormInput,
} from "@/lib/webhooks/helpers";
import {
  API_BASE_URL,
  createFormTrigger,
  createSchedule,
  createWebhookTrigger,
  deleteFormTrigger,
  deleteSchedule,
  deleteWebhookTrigger,
  disableFormTrigger,
  disableWebhookTrigger,
  enableFormTrigger,
  enableWebhookTrigger,
  getFormSubmissionsPage,
  getWebhookDeliveriesPage,
  getWorkflowTriggers,
  previewCronSchedule,
  triggerScheduleLifecycle,
  updateSchedule,
} from "@/services/api";
import type { FormSubmission } from "@/types/form";
import type { WebhookDelivery } from "@/types/webhook";
import type { NextFirePreview } from "@/types/workflow";
import type {
  ConfigurableTriggerType,
  WorkflowTriggersResponse,
  WorkflowTriggerSummary,
} from "@/types/trigger";
import { getBrowserTimeZone } from "@/utils/schedulingHelpers";

const inputClass =
  "min-h-9 w-full rounded-md border border-[#344D78] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none disabled:cursor-not-allowed disabled:opacity-60";
const labelClass = "mb-1.5 block text-[11px] font-medium text-[#9FB1CA]";

type TriggerFieldErrors = Partial<Record<string, string>>;
type ClientValidationFailure = {
  error: string;
  fieldErrors: TriggerFieldErrors;
};
type DeleteConfirmation = {
  type: ConfigurableTriggerType;
  id: number;
  name: string;
};

function triggerFieldErrorId(field: string): string {
  return `trigger-${field.replace(/[^a-zA-Z0-9_-]/g, "-")}-error`;
}

function TriggerFieldError({ field, errors }: { field: string; errors?: TriggerFieldErrors }) {
  const message = errors?.[field];
  if (!message) return null;
  return (
    <span id={triggerFieldErrorId(field)} className="mt-1 block text-[11px] leading-4 text-rose-300">
      {message}
    </span>
  );
}

function newWebhookForm(workflowId: number): CreateWebhookTriggerFormInput {
  return {
    workflowId: String(workflowId),
    triggerKey: `workflow-${workflowId}-hook`,
    name: `Workflow ${workflowId} webhook`,
    eventType: "workflow.event",
    signingSecret: "",
    replayWindowSeconds: "300",
  };
}

function newFormTriggerForm(workflowId: number): CreateFormTriggerInput {
  return {
    workflowId: String(workflowId),
    formKey: `workflow-${workflowId}-intake`,
    name: `Workflow ${workflowId} intake`,
    description: "",
    fields: [{ ...DEFAULT_FORM_FIELD }],
  };
}

type PendingNavigation =
  | { kind: "close" }
  | { kind: "mode"; mode: WorkflowTriggerMode }
  | { kind: "link"; href: string };

type LifecycleConfirmation = {
  type: ConfigurableTriggerType;
  id: number;
  enable: boolean;
  name: string;
};

export interface TriggerConfigurationPanelProps {
  workflowId: number | null;
  loadedVersion: number | null;
  open: boolean;
  mode: WorkflowTriggerMode;
  runningWorkflow: boolean;
  onModeChange: (mode: WorkflowTriggerMode) => void;
  onOpenChange: (open: boolean) => void;
  onSummaryChange: (summary: WorkflowTriggerSummary) => void;
  onDirtyChange: (dirty: boolean) => void;
  onRunWorkflow: () => void;
}

export default function TriggerConfigurationPanel({
  workflowId,
  loadedVersion,
  open,
  mode,
  runningWorkflow,
  onModeChange,
  onOpenChange,
  onSummaryChange,
  onDirtyChange,
  onRunWorkflow,
}: TriggerConfigurationPanelProps) {
  const router = useRouter();
  const browserTimezone = useMemo(() => getBrowserTimeZone(), []);
  const [triggers, setTriggers] = useState<WorkflowTriggersResponse | null>(null);
  const [loadedRequestKey, setLoadedRequestKey] = useState<string | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadNonce, setReloadNonce] = useState(0);
  const [creatingNew, setCreatingNew] = useState(true);
  const [selectedScheduleId, setSelectedScheduleId] = useState<number | null>(null);
  const [selectedWebhookId, setSelectedWebhookId] = useState<number | null>(null);
  const [selectedFormId, setSelectedFormId] = useState<number | null>(null);
  const [scheduleForm, setScheduleForm] = useState(() =>
    createScheduleTriggerForm(workflowId ?? 0, loadedVersion ?? 1, browserTimezone),
  );
  const [savedScheduleForm, setSavedScheduleForm] = useState(scheduleForm);
  const [webhookForm, setWebhookForm] = useState(() => newWebhookForm(workflowId ?? 0));
  const [savedWebhookForm, setSavedWebhookForm] = useState(webhookForm);
  const [formTriggerForm, setFormTriggerForm] = useState(() => newFormTriggerForm(workflowId ?? 0));
  const [savedFormTriggerForm, setSavedFormTriggerForm] = useState(formTriggerForm);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [feedbackSuccess, setFeedbackSuccess] = useState<string | null>(null);
  const [validationFailure, setValidationFailure] = useState<ClientValidationFailure | null>(null);
  const [actionBusy, setActionBusy] = useState(false);
  const [pendingNavigation, setPendingNavigation] = useState<PendingNavigation | null>(null);
  const [lifecycleConfirmation, setLifecycleConfirmation] = useState<LifecycleConfirmation | null>(null);
  const [deleteConfirmation, setDeleteConfirmation] = useState<DeleteConfirmation | null>(null);
  const [oneTimeSecret, setOneTimeSecret] = useState<string | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [preview, setPreview] = useState<NextFirePreview | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [latestDelivery, setLatestDelivery] = useState<WebhookDelivery | null>(null);
  const [latestSubmission, setLatestSubmission] = useState<FormSubmission | null>(null);
  const initializedWorkflowRef = useRef<number | null>(null);
  const previousModeRef = useRef<WorkflowTriggerMode>(mode);
  const errorSummaryRef = useRef<HTMLDivElement>(null);
  const focusErrorSummaryRef = useRef(false);
  const fieldInputRefs = useRef<Record<string, HTMLElement | null>>({});
  // Opening the drawer starts a fresh read session so the configuration on screen
  // is always the authoritative one. React's "adjust state when a prop changes"
  // pattern is used instead of an effect to avoid a cascading render.
  const [previousOpen, setPreviousOpen] = useState(open);
  const [openSession, setOpenSession] = useState(0);
  if (open !== previousOpen) {
    setPreviousOpen(open);
    if (open) setOpenSession((value) => value + 1);
  }
  const requestKey = `${workflowId ?? "new"}:${openSession}:${reloadNonce}`;
  const refreshing = Boolean(workflowId && loadedRequestKey !== requestKey);
  const loading = Boolean(workflowId && !triggers && refreshing);

  const selectedSchedule = creatingNew
    ? null
    : triggers?.schedules.content.find((item) => item.id === selectedScheduleId) ?? null;
  const selectedWebhook = creatingNew
    ? null
    : triggers?.webhooks.content.find((item) => item.id === selectedWebhookId) ?? null;
  const selectedForm = creatingNew
    ? null
    : triggers?.forms.content.find((item) => item.id === selectedFormId) ?? null;

  const dirty =
    mode === "SCHEDULE"
      ? hasTriggerDraftChanges(scheduleForm, savedScheduleForm)
      : mode === "WEBHOOK" && creatingNew
        ? hasTriggerDraftChanges(webhookForm, savedWebhookForm)
        : mode === "FORM" && creatingNew
          ? hasTriggerDraftChanges(formTriggerForm, savedFormTriggerForm)
          : false;
  const dirtyRef = useRef(dirty);
  useEffect(() => {
    dirtyRef.current = dirty;
  }, [dirty]);
  const readOnly = Boolean(
    triggers && loadedVersion !== null && loadedVersion !== triggers.currentVersion,
  );

  useEffect(() => onDirtyChange(dirty), [dirty, onDirtyChange]);

  useEffect(() => {
    if (!focusErrorSummaryRef.current) return;
    focusErrorSummaryRef.current = false;
    errorSummaryRef.current?.focus();
  }, [validationFailure]);

  useEffect(() => {
    if (!dirty) return;
    const guard = (event: BeforeUnloadEvent) => {
      event.preventDefault();
    };
    window.addEventListener("beforeunload", guard);
    return () => window.removeEventListener("beforeunload", guard);
  }, [dirty]);

  const activateMode = useCallback(
    (nextMode: WorkflowTriggerMode, data: WorkflowTriggersResponse | null) => {
      previousModeRef.current = nextMode;
      onModeChange(nextMode);
      setFeedbackError(null);
      setFeedbackSuccess(null);
      setValidationFailure(null);
      setPreview(null);
      setLatestDelivery(null);
      setLatestSubmission(null);
      // A one-time signing secret belongs to the webhook it was issued for; it must
      // never stay on screen next to a different record or trigger mode.
      setOneTimeSecret(null);
      if (!workflowId) return;
      const currentVersion = data?.currentVersion ?? loadedVersion ?? 1;
      if (nextMode === "SCHEDULE") {
        const first = data?.schedules.content[0] ?? null;
        setCreatingNew(!first);
        setSelectedScheduleId(first?.id ?? null);
        const nextForm = first
          ? scheduleToTriggerForm(first)
          : createScheduleTriggerForm(workflowId, currentVersion, browserTimezone);
        setScheduleForm(nextForm);
        setSavedScheduleForm(nextForm);
      } else if (nextMode === "WEBHOOK") {
        const first = data?.webhooks.content[0] ?? null;
        setCreatingNew(!first);
        setSelectedWebhookId(first?.id ?? null);
        const nextForm = newWebhookForm(workflowId);
        setWebhookForm(nextForm);
        setSavedWebhookForm(nextForm);
      } else if (nextMode === "FORM") {
        const first = data?.forms.content[0] ?? null;
        setCreatingNew(!first);
        setSelectedFormId(first?.id ?? null);
        const nextForm = newFormTriggerForm(workflowId);
        setFormTriggerForm(nextForm);
        setSavedFormTriggerForm(nextForm);
      }
    },
    [browserTimezone, loadedVersion, onModeChange, workflowId],
  );

  /**
   * Re-applies freshly loaded trigger data to the current mode without losing the
   * user's selection: the previously selected record wins when it still exists,
   * otherwise the first remaining record (or a blank draft) is used.
   */
  const reconcileMode = useCallback(
    (data: WorkflowTriggersResponse | null) => {
      if (!workflowId) return;
      const currentVersion = data?.currentVersion ?? loadedVersion ?? 1;
      if (mode === "SCHEDULE") {
        const records = data?.schedules.content ?? [];
        const next = reconcileTriggerSelection(records, selectedScheduleId);
        setCreatingNew(!next);
        setSelectedScheduleId(next?.id ?? null);
        const nextForm = next
          ? scheduleToTriggerForm(next)
          : createScheduleTriggerForm(workflowId, currentVersion, browserTimezone);
        setScheduleForm(nextForm);
        setSavedScheduleForm(nextForm);
      } else if (mode === "WEBHOOK") {
        const records = data?.webhooks.content ?? [];
        const next = reconcileTriggerSelection(records, selectedWebhookId);
        setCreatingNew(!next);
        setSelectedWebhookId(next?.id ?? null);
        const nextForm = newWebhookForm(workflowId);
        setWebhookForm(nextForm);
        setSavedWebhookForm(nextForm);
      } else if (mode === "FORM") {
        const records = data?.forms.content ?? [];
        const next = reconcileTriggerSelection(records, selectedFormId);
        setCreatingNew(!next);
        setSelectedFormId(next?.id ?? null);
        const nextForm = newFormTriggerForm(workflowId);
        setFormTriggerForm(nextForm);
        setSavedFormTriggerForm(nextForm);
      }
    },
    [
      browserTimezone,
      loadedVersion,
      mode,
      selectedFormId,
      selectedScheduleId,
      selectedWebhookId,
      workflowId,
    ],
  );

  // The panel is remounted per workflow (key={workflowId}), so a new workflow
  // always starts from a clean trigger context.
  useEffect(() => {
    if (!workflowId || loadedRequestKey === requestKey) return;
    const token = getActiveAuthToken(getStoredAuthToken());
    if (!token) {
      const timer = window.setTimeout(() => {
        setLoadError("Sign in to load this workflow's trigger configuration.");
        setLoadedRequestKey(requestKey);
      }, 0);
      return () => window.clearTimeout(timer);
    }
    let cancelled = false;
    getWorkflowTriggers(workflowId, token)
      .then((data) => {
        if (cancelled) return;
        setTriggers(data);
        setLoadError(null);
        onSummaryChange(summarizeWorkflowTriggers(data));
        if (initializedWorkflowRef.current !== workflowId) {
          initializedWorkflowRef.current = workflowId;
          activateMode(summarizeWorkflowTriggers(data).mode, data);
        } else if (!dirtyRef.current) {
          reconcileMode(data);
        }
      })
      .catch((error) => {
        if (!cancelled) {
          setLoadError(error instanceof Error ? error.message : "Failed to load trigger configuration.");
        }
      })
      .finally(() => {
        if (!cancelled) setLoadedRequestKey(requestKey);
      });
    return () => {
      cancelled = true;
    };
  }, [activateMode, loadedRequestKey, onSummaryChange, reconcileMode, reloadNonce, requestKey, workflowId]);

  useEffect(() => {
    if (previousModeRef.current === mode) return;
    previousModeRef.current = mode;
    if (initializedWorkflowRef.current === workflowId && !dirtyRef.current) {
      activateMode(mode, triggers);
    }
  }, [activateMode, mode, triggers, workflowId]);

  useEffect(() => {
    if (!open || !selectedWebhook || creatingNew) return;
    const token = getActiveAuthToken(getStoredAuthToken());
    if (!token) return;
    let cancelled = false;
    getWebhookDeliveriesPage(selectedWebhook.id, token, 0, 1)
      .then((page) => {
        if (!cancelled) setLatestDelivery(page.content[0] ?? null);
      })
      .catch(() => {
        if (!cancelled) setLatestDelivery(null);
      });
    return () => {
      cancelled = true;
    };
  }, [creatingNew, open, selectedWebhook, triggers]);

  useEffect(() => {
    if (!open || !selectedForm || creatingNew) return;
    const token = getActiveAuthToken(getStoredAuthToken());
    if (!token) return;
    let cancelled = false;
    getFormSubmissionsPage(selectedForm.id, token, 0, 1)
      .then((page) => {
        if (!cancelled) setLatestSubmission(page.content[0] ?? null);
      })
      .catch(() => {
        if (!cancelled) setLatestSubmission(null);
      });
    return () => {
      cancelled = true;
    };
  }, [creatingNew, open, selectedForm, triggers]);

  const showValidationFailure = (error: string, fieldErrors: TriggerFieldErrors) => {
    focusErrorSummaryRef.current = true;
    setValidationFailure({ error, fieldErrors });
    setFeedbackError(null);
    setFeedbackSuccess(null);
  };

  const clearValidationField = (field: string) => {
    setValidationFailure((current) => {
      if (!current || current.fieldErrors[field] === undefined) return current;
      const fieldErrors = { ...current.fieldErrors };
      delete fieldErrors[field];
      return Object.keys(fieldErrors).length === 0 ? null : { ...current, fieldErrors };
    });
  };

  const focusTriggerField = (field: string) => {
    fieldInputRefs.current[field]?.focus();
  };

  const resetCurrentDraft = () => {
    if (mode === "SCHEDULE") setScheduleForm(savedScheduleForm);
    else if (mode === "WEBHOOK") setWebhookForm(savedWebhookForm);
    else if (mode === "FORM") setFormTriggerForm(savedFormTriggerForm);
    setFeedbackError(null);
    setValidationFailure(null);
  };

  const requestMode = (nextMode: WorkflowTriggerMode) => {
    if (nextMode === mode) return;
    if (dirty) setPendingNavigation({ kind: "mode", mode: nextMode });
    else activateMode(nextMode, triggers);
  };

  const requestClose = useCallback(() => {
    if (dirtyRef.current) {
      setPendingNavigation({ kind: "close" });
      return;
    }
    setOneTimeSecret(null);
    onOpenChange(false);
  }, [onOpenChange]);

  const requestLinkNavigation = (event: ReactMouseEvent<HTMLAnchorElement>, href: string) => {
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    if (dirty) setPendingNavigation({ kind: "link", href });
    else router.push(href);
  };

  const confirmNavigation = () => {
    const pending = pendingNavigation;
    setPendingNavigation(null);
    onDirtyChange(false);
    resetCurrentDraft();
    if (pending?.kind === "close") {
      setOneTimeSecret(null);
      onOpenChange(false);
    } else if (pending?.kind === "mode") activateMode(pending.mode, triggers);
    else if (pending?.kind === "link") router.push(pending.href);
  };

  const requireToken = (): string => {
    const token = getActiveAuthToken(getStoredAuthToken());
    if (!token) throw new Error("Your session has expired. Sign in again before saving trigger configuration.");
    return token;
  };

  const handleSaveSchedule = async () => {
    const validation = validateScheduleTriggerFields(scheduleForm);
    if (!validation.ok) {
      showValidationFailure(validation.error, validation.fieldErrors);
      return;
    }
    setValidationFailure(null);
    setActionBusy(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const token = requireToken();
      const saved = selectedSchedule
        ? await updateSchedule(
            selectedSchedule.id,
            (() => {
              const payload = toUpdateSchedulePayload(scheduleForm, selectedSchedule.version);
              if (!isUpdateSchedulePayload(payload)) throw new Error(payload.error);
              return payload;
            })(),
            token,
          )
        : await createSchedule(validation.payload, token);
      const nextForm = scheduleToTriggerForm(saved);
      setScheduleForm(nextForm);
      setSavedScheduleForm(nextForm);
      setCreatingNew(false);
      setSelectedScheduleId(saved.id);
      setFeedbackSuccess(`Schedule "${saved.name}" saved. It is ${saved.enabled ? (saved.paused ? "paused" : "enabled") : "disabled"}.`);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to save schedule. Your changes are still here.");
    } finally {
      setActionBusy(false);
    }
  };

  const handlePreview = async () => {
    const validation = validateScheduleTriggerFields(scheduleForm);
    if (!validation.ok) {
      showValidationFailure(validation.error, validation.fieldErrors);
      return;
    }
    setValidationFailure(null);
    setPreviewLoading(true);
    setFeedbackError(null);
    try {
      const result = await previewCronSchedule(
        validation.payload.cronExpression,
        validation.payload.timezone,
        5,
        requireToken(),
      );
      setPreview(result);
    } catch (error) {
      setPreview(null);
      setFeedbackError(error instanceof Error ? error.message : "Cron preview failed.");
    } finally {
      setPreviewLoading(false);
    }
  };

  const handleSaveWebhook = async () => {
    const validation = validateCreateWebhookTriggerFields(webhookForm);
    if (!validation.ok) {
      showValidationFailure(validation.error, validation.fieldErrors);
      return;
    }
    setValidationFailure(null);
    setActionBusy(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const created = await createWebhookTrigger(validation.payload, requireToken());
      setSelectedWebhookId(created.id);
      setCreatingNew(false);
      setOneTimeSecret(created.signingSecret ?? null);
      const reset = newWebhookForm(workflowId ?? 0);
      setWebhookForm(reset);
      setSavedWebhookForm(reset);
      setFeedbackSuccess(`Webhook "${created.name}" created and enabled.`);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to create webhook. Your changes are still here.");
    } finally {
      setActionBusy(false);
    }
  };

  const handleSaveForm = async () => {
    const validation = validateCreateFormTriggerFields(formTriggerForm);
    if (!validation.ok) {
      showValidationFailure(validation.error, validation.fieldErrors);
      return;
    }
    setValidationFailure(null);
    setActionBusy(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const created = await createFormTrigger(validation.payload, requireToken());
      setSelectedFormId(created.id);
      setCreatingNew(false);
      const reset = newFormTriggerForm(workflowId ?? 0);
      setFormTriggerForm(reset);
      setSavedFormTriggerForm(reset);
      setFeedbackSuccess(`Form "${created.name}" created and enabled.`);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to create form. Your changes are still here.");
    } finally {
      setActionBusy(false);
    }
  };

  const handleLifecycle = async () => {
    const confirmation = lifecycleConfirmation;
    if (!confirmation) return;
    setActionBusy(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const token = requireToken();
      if (confirmation.type === "SCHEDULE") {
        await triggerScheduleLifecycle(confirmation.id, confirmation.enable ? "enable" : "disable", token);
      } else if (confirmation.type === "WEBHOOK") {
        await (confirmation.enable
          ? enableWebhookTrigger(confirmation.id, token)
          : disableWebhookTrigger(confirmation.id, token));
      } else {
        await (confirmation.enable
          ? enableFormTrigger(confirmation.id, token)
          : disableFormTrigger(confirmation.id, token));
      }
      setFeedbackSuccess(`${confirmation.name} ${confirmation.enable ? "enabled" : "disabled"}.`);
      setLifecycleConfirmation(null);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to update trigger state.");
    } finally {
      setActionBusy(false);
    }
  };

  const handleSchedulePause = async (pause: boolean) => {
    if (!selectedSchedule) return;
    setActionBusy(true);
    setFeedbackError(null);
    try {
      await triggerScheduleLifecycle(selectedSchedule.id, pause ? "pause" : "resume", requireToken());
      setFeedbackSuccess(`Schedule ${pause ? "paused" : "resumed"}.`);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to update schedule state.");
    } finally {
      setActionBusy(false);
    }
  };

  const handleDelete = async () => {
    const confirmation = deleteConfirmation;
    if (!confirmation) return;
    setActionBusy(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const token = requireToken();
      if (confirmation.type === "SCHEDULE") {
        await deleteSchedule(confirmation.id, token);
        setSelectedScheduleId(null);
      } else if (confirmation.type === "WEBHOOK") {
        await deleteWebhookTrigger(confirmation.id, token);
        setSelectedWebhookId(null);
        setOneTimeSecret(null);
      } else {
        await deleteFormTrigger(confirmation.id, token);
        setSelectedFormId(null);
      }
      setDeleteConfirmation(null);
      setCreatingNew(true);
      setLatestDelivery(null);
      setLatestSubmission(null);
      setFeedbackSuccess(`${confirmation.name} deleted.`);
      setReloadNonce((value) => value + 1);
    } catch (error) {
      setFeedbackError(error instanceof Error ? error.message : "Failed to delete trigger.");
    } finally {
      setActionBusy(false);
    }
  };

  const copyText = async (key: string, value: string) => {
    try {
      await navigator.clipboard.writeText(value);
      setCopiedKey(key);
      window.setTimeout(() => setCopiedKey((current) => (current === key ? null : current)), 1800);
    } catch {
      setFeedbackError("Clipboard access is unavailable. Select and copy the value manually.");
    }
  };

  const beginNew = () => {
    if (!workflowId) return;
    setCreatingNew(true);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    setValidationFailure(null);
    setOneTimeSecret(null);
    if (mode === "SCHEDULE") {
      const next = createScheduleTriggerForm(
        workflowId,
        triggers?.currentVersion ?? loadedVersion ?? 1,
        browserTimezone,
      );
      setScheduleForm(next);
      setSavedScheduleForm(next);
    } else if (mode === "WEBHOOK") {
      const next = newWebhookForm(workflowId);
      setWebhookForm(next);
      setSavedWebhookForm(next);
    } else if (mode === "FORM") {
      const next = newFormTriggerForm(workflowId);
      setFormTriggerForm(next);
      setSavedFormTriggerForm(next);
    }
  };

  const selectRecord = (id: number) => {
    if (dirty || !triggers) return;
    setCreatingNew(false);
    setLatestDelivery(null);
    setLatestSubmission(null);
    setValidationFailure(null);
    // Switching to another record must never leave a previous secret on screen.
    setOneTimeSecret(null);
    if (mode === "SCHEDULE") {
      const schedule = triggers.schedules.content.find((item) => item.id === id);
      if (!schedule) return;
      setSelectedScheduleId(id);
      const next = scheduleToTriggerForm(schedule);
      setScheduleForm(next);
      setSavedScheduleForm(next);
    } else if (mode === "WEBHOOK") setSelectedWebhookId(id);
    else if (mode === "FORM") setSelectedFormId(id);
  };

  const currentRecords = mode === "SCHEDULE"
    ? triggers?.schedules.content ?? []
    : mode === "WEBHOOK"
      ? triggers?.webhooks.content ?? []
      : mode === "FORM"
        ? triggers?.forms.content ?? []
        : [];
  const selectedRecordId = mode === "SCHEDULE" ? selectedScheduleId : mode === "WEBHOOK" ? selectedWebhookId : selectedFormId;
  const validationFieldErrors = Object.entries(validationFailure?.fieldErrors ?? {}).filter(
    (entry): entry is [string, string] => typeof entry[1] === "string",
  );

  const lifecycleButton = (type: ConfigurableTriggerType, id: number, enabled: boolean, name: string) => (
    <Button
      type="button"
      size="small"
      variant="outlined"
      disabled={actionBusy || dirty || readOnly}
      startIcon={<Power className="h-3.5 w-3.5" aria-hidden="true" />}
      onClick={() => setLifecycleConfirmation({ type, id, enable: !enabled, name })}
    >
      {enabled ? "Disable" : "Enable"}
    </Button>
  );

  const deleteButton = (type: ConfigurableTriggerType, id: number, name: string) => (
    <Button
      type="button"
      size="small"
      variant="text"
      color="error"
      disabled={actionBusy || dirty || readOnly}
      startIcon={<Trash2 className="h-3.5 w-3.5" aria-hidden="true" />}
      onClick={() => setDeleteConfirmation({ type, id, name })}
    >
      Delete
    </Button>
  );

  return (
    <>
      <Drawer
        anchor="right"
        open={open}
        onClose={requestClose}
        sx={{ "& .MuiDrawer-paper": { width: { xs: "100%", sm: 580 }, maxWidth: "100%" } }}
      >
        <div className="flex h-full min-h-0 flex-col bg-[#0C1628] text-[#F1F5FA]">
          <header className="border-b border-[#243656] px-4 py-4 sm:px-5">
            <div className="flex items-start justify-between gap-3">
              <div>
                <p className="text-[10px] font-semibold uppercase tracking-[0.14em] text-[#F7B267]">Workflow start</p>
                <h2 className="mt-1 text-base font-semibold">Trigger configuration</h2>
                <p className="mt-1 text-xs leading-5 text-[#9FB1CA]">
                  Live triggers for workflow {workflowId ? `#${workflowId}` : "draft"}. Saving a trigger does not publish a new workflow version.
                </p>
              </div>
              <button
                type="button"
                aria-label="Close trigger configuration"
                onClick={requestClose}
                className="rounded-md border border-[#344D78] p-2 text-[#9FB1CA] hover:bg-[#182948] hover:text-white"
              >
                <X className="h-4 w-4" aria-hidden="true" />
              </button>
            </div>
          </header>

          <div className="min-h-0 flex-1 overflow-y-auto px-4 py-4 sm:px-5">
            {!workflowId ? (
              <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-5">
                <h3 className="text-sm font-semibold">Save the workflow first</h3>
                <p className="mt-2 text-xs leading-5 text-[#9FB1CA]">
                  Manual mode is available now. Create the workflow before registering durable schedules, webhooks, or hosted forms.
                </p>
              </div>
            ) : loading ? (
              <div role="status" className="space-y-3" aria-label="Loading trigger configuration">
                {[0, 1, 2].map((item) => <div key={item} className="h-20 animate-pulse rounded-lg bg-[#12203A]" />)}
              </div>
            ) : loadError && !triggers ? (
              <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-4 text-xs text-rose-200">
                <p>{loadError}</p>
                <Button className="mt-3" size="small" variant="outlined" onClick={() => setReloadNonce((value) => value + 1)}>Retry</Button>
              </div>
            ) : (
              <>
                {loadError && triggers && (
                  <div role="alert" className="mb-4 rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-200">
                    {loadError} The last successfully loaded configuration is shown.
                  </div>
                )}
                <div role="group" aria-label="Trigger type" className="grid grid-cols-2 gap-2">
                  {([
                    { id: "MANUAL", label: "Manual", description: "Run on demand", icon: Play },
                    { id: "SCHEDULE", label: "Schedule", description: "Recurring cron", icon: CalendarClock },
                    { id: "WEBHOOK", label: "Webhook", description: "Signed HTTP event", icon: Webhook },
                    { id: "FORM", label: "Form submission", description: "Hosted public form", icon: ClipboardList },
                  ] as const).map((option) => {
                    const Icon = option.icon;
                    return (
                      <button
                        key={option.id}
                        type="button"
                        aria-pressed={mode === option.id}
                        onClick={() => requestMode(option.id)}
                        className={`min-h-[68px] rounded-lg border p-3 text-left transition-colors ${
                          mode === option.id
                            ? "border-[#F59E3F] bg-[#F59E3F]/10"
                            : "border-[#344D78] bg-[#070E1B] hover:bg-[#12203A]"
                        }`}
                      >
                        <span className="flex items-center gap-2 text-xs font-semibold">
                          <Icon className="h-4 w-4 text-[#F7B267]" aria-hidden="true" />
                          {option.label}
                        </span>
                        <span className="mt-1 block text-[11px] text-[#9FB1CA]">{option.description}</span>
                      </button>
                    );
                  })}
                </div>

                {readOnly && (
                  <div className="mt-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-xs leading-5 text-amber-200">
                    You are viewing historical workflow v{loadedVersion}. Triggers belong to the live workflow (currently v{triggers?.currentVersion}); editing is disabled here. Load the current version to make changes.
                  </div>
                )}

                {triggers?.legacySchedule.scheduled && (
                  <div className="mt-4 rounded-lg border border-[#344D78] bg-[#070E1B] p-3 text-xs leading-5 text-[#9FB1CA]">
                    <strong className="text-[#F1F5FA]">Legacy one-shot schedule:</strong> {triggers.legacySchedule.scheduledAt ?? "date unavailable"}. This remains owned by the existing workflow scheduler and is separate from durable recurring schedules below.
                  </div>
                )}

                {validationFailure && (
                  <div
                    ref={errorSummaryRef}
                    role="alert"
                    tabIndex={-1}
                    aria-labelledby="trigger-validation-title"
                    className="mt-4 rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs leading-5 text-rose-200 focus:outline focus:outline-2 focus:outline-[#F59E3F]"
                  >
                    <div className="flex items-start gap-2">
                      <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
                      <div className="min-w-0 flex-1">
                        <p id="trigger-validation-title" className="font-semibold">Review trigger configuration</p>
                        {validationFieldErrors.length === 0 ? (
                          <p className="mt-1">{validationFailure.error}</p>
                        ) : (
                          <>
                            <p className="mt-1">Correct the highlighted fields and submit again.</p>
                            <ul className="mt-2 space-y-1.5">
                              {validationFieldErrors.map(([field, message]) => (
                                <li key={field}>
                                  <button
                                    type="button"
                                    onClick={() => focusTriggerField(field)}
                                    className="text-left underline decoration-rose-300/50 underline-offset-2 hover:text-white"
                                  >
                                    {message} <span className="text-rose-100">Go to field.</span>
                                  </button>
                                </li>
                              ))}
                            </ul>
                          </>
                        )}
                      </div>
                    </div>
                  </div>
                )}
                {feedbackError && (
                  <div role="alert" className="mt-4 flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs leading-5 text-rose-200">
                    <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
                    <span>{feedbackError}</span>
                  </div>
                )}
                {feedbackSuccess && (
                  <div role="status" className="mt-4 flex items-start gap-2 rounded-lg border border-emerald-500/40 bg-emerald-500/10 p-3 text-xs leading-5 text-emerald-200">
                    <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
                    <span>{feedbackSuccess}</span>
                  </div>
                )}

                <section className="mt-5" aria-labelledby="trigger-context-title">
                  <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[#243656] pb-3">
                    <div>
                      <h3 id="trigger-context-title" className="text-sm font-semibold">
                        {mode === "MANUAL" ? "Manual execution" : mode === "SCHEDULE" ? "Recurring schedule" : mode === "WEBHOOK" ? "Inbound webhook" : "Hosted form"}
                      </h3>
                      <p className="mt-1 text-[11px] text-[#9FB1CA]">
                        {mode === "MANUAL"
                          ? "No registration is needed. Run uses the selected immutable workflow version."
                          : mode === "SCHEDULE"
                            ? "Choose current-at-fire-time or pin every run to an immutable version."
                            : mode === "WEBHOOK"
                              ? "Signed events dispatch the current workflow version at delivery time."
                              : "Validated submissions dispatch the current workflow version at delivery time."}
                      </p>
                    </div>
                    <div className="flex items-center gap-2">
                      {dirty && <StatusBadge status="WARNING" label="Unsaved changes" />}
                      {!dirty && mode !== "MANUAL" && <StatusBadge status="COMPLETED" label={creatingNew ? "New draft" : "Saved configuration"} />}
                      <Button size="small" variant="text" onClick={() => setReloadNonce((value) => value + 1)} disabled={refreshing || dirty} startIcon={<RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />}>Refresh</Button>
                    </div>
                  </div>

                  {mode !== "MANUAL" && (
                    <div className="mt-3 flex flex-wrap items-end gap-2">
                      <label className="min-w-0 flex-1">
                        <span className={labelClass}>Saved {mode.toLowerCase()} triggers</span>
                        <select
                          aria-label={`Saved ${mode.toLowerCase()} triggers`}
                          value={creatingNew ? "new" : selectedRecordId ?? ""}
                          disabled={dirty || currentRecords.length === 0}
                          onChange={(event) => {
                            if (event.target.value === "new") beginNew();
                            else selectRecord(Number(event.target.value));
                          }}
                          className={inputClass}
                        >
                          {creatingNew && <option value="new">New configuration</option>}
                          {currentRecords.map((record) => <option key={record.id} value={record.id}>#{record.id} · {record.name}</option>)}
                        </select>
                      </label>
                      <Button size="small" variant="outlined" disabled={dirty || readOnly} onClick={beginNew} startIcon={<Plus className="h-3.5 w-3.5" aria-hidden="true" />}>New</Button>
                      <Link
                        href={mode === "SCHEDULE" ? "/schedules" : mode === "WEBHOOK" ? "/webhooks" : "/forms"}
                        onClick={(event) => requestLinkNavigation(event, mode === "SCHEDULE" ? "/schedules" : mode === "WEBHOOK" ? "/webhooks" : "/forms")}
                        className="inline-flex min-h-9 items-center gap-1 rounded-md px-2 text-xs text-[#F7B267] hover:underline"
                      >
                        Manage <ExternalLink className="h-3 w-3" aria-hidden="true" />
                      </Link>
                    </div>
                  )}

                  {mode === "MANUAL" && (
                    <div className="mt-4 rounded-lg border border-[#344D78] bg-[#070E1B] p-4">
                      <p className="text-xs leading-5 text-[#9FB1CA]">
                        Manual runs execute the immutable version selected in this Designer
                        {loadedVersion !== null ? ` (v${loadedVersion})` : ""}. No manual trigger record is created,
                        and any saved schedule, webhook or form trigger stays active independently of Run.
                      </p>
                      <Button className="mt-4" variant="contained" size="small" disabled={runningWorkflow} onClick={onRunWorkflow} startIcon={<Play className="h-3.5 w-3.5" aria-hidden="true" />}>
                        {runningWorkflow ? "Starting..." : "Run workflow"}
                      </Button>
                    </div>
                  )}

                  {mode === "SCHEDULE" && (
                    <form
                      className="mt-4"
                      onSubmit={(event) => {
                        event.preventDefault();
                        void handleSaveSchedule();
                      }}
                    >
                      <fieldset disabled={readOnly} className="space-y-4">
                        {selectedSchedule && (
                          <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#344D78] bg-[#070E1B] p-3">
                            <StatusBadge status={!selectedSchedule.enabled ? "IDLE" : selectedSchedule.paused ? "PAUSED" : "ACTIVE"} label={!selectedSchedule.enabled ? "Disabled" : selectedSchedule.paused ? "Paused" : "Active"} />
                            <span className="text-[11px] text-[#9FB1CA]">Next fire: {formatTriggerTime(selectedSchedule.nextFireAt)}</span>
                            <span className="grow" />
                            {selectedSchedule.enabled && <Button type="button" size="small" variant="text" disabled={actionBusy || dirty} onClick={() => void handleSchedulePause(!selectedSchedule.paused)}>{selectedSchedule.paused ? "Resume" : "Pause"}</Button>}
                            {lifecycleButton("SCHEDULE", selectedSchedule.id, selectedSchedule.enabled, selectedSchedule.name)}
                            {deleteButton("SCHEDULE", selectedSchedule.id, selectedSchedule.name)}
                            <Link
                              href={`/schedules/${selectedSchedule.id}`}
                              onClick={(event) => requestLinkNavigation(event, `/schedules/${selectedSchedule.id}`)}
                              className="text-xs text-[#F7B267] hover:underline"
                            >
                              Details
                            </Link>
                          </div>
                        )}
                        <div className="grid gap-3 sm:grid-cols-2">
                          <label className="sm:col-span-2">
                            <span className={labelClass}>Schedule name</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.name = element;
                              }}
                              aria-label="Schedule name"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.name)}
                              aria-describedby={validationFailure?.fieldErrors.name ? triggerFieldErrorId("name") : undefined}
                              className={inputClass}
                              maxLength={255}
                              value={scheduleForm.name}
                              onChange={(event) => {
                                setScheduleForm({ ...scheduleForm, name: event.target.value });
                                clearValidationField("name");
                              }}
                            />
                            <TriggerFieldError field="name" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>Cron expression</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.cronExpression = element;
                              }}
                              aria-label="Cron expression"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.cronExpression)}
                              aria-describedby={validationFailure?.fieldErrors.cronExpression ? triggerFieldErrorId("cronExpression") : undefined}
                              className={`${inputClass} font-mono`}
                              maxLength={128}
                              value={scheduleForm.cronExpression}
                              onChange={(event) => {
                                setScheduleForm({ ...scheduleForm, cronExpression: event.target.value });
                                clearValidationField("cronExpression");
                                setPreview(null);
                              }}
                            />
                            <TriggerFieldError field="cronExpression" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>IANA timezone</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.timezone = element;
                              }}
                              aria-label="IANA timezone"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.timezone)}
                              aria-describedby={validationFailure?.fieldErrors.timezone ? triggerFieldErrorId("timezone") : undefined}
                              className={inputClass}
                              maxLength={64}
                              value={scheduleForm.timezone}
                              onChange={(event) => {
                                setScheduleForm({ ...scheduleForm, timezone: event.target.value });
                                clearValidationField("timezone");
                                setPreview(null);
                              }}
                            />
                            <TriggerFieldError field="timezone" errors={validationFailure?.fieldErrors} />
                          </label>
                        </div>
                        <div className="flex flex-wrap gap-2">
                          {(["0 * * * * *", "0 */5 * * * *", "0 0 * * * *", "0 0 9 * * *"] as const).map((cron) => (
                            <button
                              key={cron}
                              type="button"
                              className="rounded border border-[#344D78] px-2 py-1 font-mono text-[10px] text-[#9FB1CA] hover:bg-[#182948]"
                              onClick={() => {
                                setScheduleForm({ ...scheduleForm, cronExpression: cron });
                                clearValidationField("cronExpression");
                                setPreview(null);
                              }}
                            >
                              {cron}
                            </button>
                          ))}
                          <Button type="button" size="small" variant="outlined" disabled={previewLoading} onClick={() => void handlePreview()}>{previewLoading ? "Checking..." : "Validate & preview"}</Button>
                        </div>
                        {preview && <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-3 text-xs"><p className="font-medium">Upcoming fire times</p><ul className="mt-2 space-y-1 font-mono text-[11px] text-[#9FB1CA]">{preview.upcomingFireTimes.map((time) => <li key={time}>{formatTriggerTime(time)}</li>)}</ul></div>}
                        <div className="grid gap-3 sm:grid-cols-2">
                          <label>
                            <span className={labelClass}>Workflow version policy</span>
                            <select
                              aria-label="Workflow version policy"
                              className={inputClass}
                              value={scheduleForm.versionPolicy}
                              onChange={(event) => {
                                setScheduleForm({ ...scheduleForm, versionPolicy: event.target.value as typeof scheduleForm.versionPolicy });
                                clearValidationField("pinnedVersion");
                              }}
                            >
                              <option value="CURRENT_VERSION_AT_FIRE_TIME">Current version at fire time</option>
                              <option value="PINNED_VERSION">Pinned immutable version</option>
                            </select>
                          </label>
                          {scheduleForm.versionPolicy === "PINNED_VERSION" && (
                            <label>
                              <span className={labelClass}>Pinned version number</span>
                              <input
                                ref={(element) => {
                                  fieldInputRefs.current.pinnedVersion = element;
                                }}
                                aria-label="Pinned version number"
                                aria-invalid={Boolean(validationFailure?.fieldErrors.pinnedVersion)}
                                aria-describedby={validationFailure?.fieldErrors.pinnedVersion ? triggerFieldErrorId("pinnedVersion") : undefined}
                                type="number"
                                min={1}
                                className={inputClass}
                                value={scheduleForm.pinnedVersionInput}
                                onChange={(event) => {
                                  setScheduleForm({ ...scheduleForm, pinnedVersionInput: event.target.value });
                                  clearValidationField("pinnedVersion");
                                }}
                              />
                              <TriggerFieldError field="pinnedVersion" errors={validationFailure?.fieldErrors} />
                            </label>
                          )}
                          <label><span className={labelClass}>Missed-fire policy</span><select aria-label="Missed-fire policy" className={inputClass} value={scheduleForm.missedFirePolicy} onChange={(event) => setScheduleForm({ ...scheduleForm, missedFirePolicy: event.target.value as typeof scheduleForm.missedFirePolicy })}><option value="SKIP">Skip missed fires</option><option value="CATCH_UP_ONCE">Catch up once</option><option value="CATCH_UP_ALL">Catch up all</option></select></label>
                          <label><span className={labelClass}>Concurrency policy</span><select aria-label="Concurrency policy" className={inputClass} value={scheduleForm.concurrencyPolicy} onChange={(event) => setScheduleForm({ ...scheduleForm, concurrencyPolicy: event.target.value as typeof scheduleForm.concurrencyPolicy })}><option value="FORBID_OVERLAPPING">Forbid overlapping</option><option value="SKIP_IF_RUNNING">Skip if running</option><option value="ALLOW">Allow overlap</option></select></label>
                        </div>
                        {!selectedSchedule && <label className="flex items-center gap-2 text-xs text-[#9FB1CA]"><input type="checkbox" className="accent-[#F59E3F]" checked={scheduleForm.enabled} onChange={(event) => setScheduleForm({ ...scheduleForm, enabled: event.target.checked })} />Enable immediately after creation</label>}
                        <div className="flex items-center justify-between gap-2 border-t border-[#243656] pt-4">
                          <Button type="button" size="small" variant="text" disabled={!dirty || actionBusy} onClick={resetCurrentDraft}>Discard changes</Button>
                          <Button type="submit" size="small" variant="contained" disabled={actionBusy || readOnly} startIcon={<Save className="h-3.5 w-3.5" aria-hidden="true" />}>{actionBusy ? "Saving..." : selectedSchedule ? "Save schedule" : "Create schedule"}</Button>
                        </div>
                      </fieldset>
                    </form>
                  )}

                  {mode === "WEBHOOK" && oneTimeSecret && (
                    <div role="status" className="mt-4 rounded-lg border border-amber-500/50 bg-amber-500/10 p-3 text-xs text-amber-200">
                      <p className="font-semibold">Copy this one-time signing secret now</p>
                      <code className="mt-2 block break-all rounded bg-[#070E1B] p-2 font-mono">{oneTimeSecret}</code>
                      <Button className="mt-2" size="small" variant="outlined" onClick={() => void copyText("secret", oneTimeSecret)}>Copy secret</Button>
                    </div>
                  )}

                  {mode === "WEBHOOK" && selectedWebhook && (
                    <div className="mt-4 space-y-4">
                      <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#344D78] bg-[#070E1B] p-3"><StatusBadge status={selectedWebhook.enabled ? "ACTIVE" : "IDLE"} label={selectedWebhook.enabled ? "Enabled" : "Disabled"} /><span className="text-[11px] text-[#9FB1CA]">Event: {selectedWebhook.eventType} · Replay window: {selectedWebhook.replayWindowSeconds}s</span><span className="grow" />{lifecycleButton("WEBHOOK", selectedWebhook.id, selectedWebhook.enabled, selectedWebhook.name)}{deleteButton("WEBHOOK", selectedWebhook.id, selectedWebhook.name)}</div>
                      <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-3"><span className={labelClass}>Signed ingress endpoint</span><code className="block break-all font-mono text-[11px] text-[#F7B267]">POST {buildWebhookEndpointUrl(selectedWebhook.triggerKey, API_BASE_URL)}</code><Button className="mt-2" size="small" variant="outlined" onClick={() => void copyText("webhook-url", buildWebhookEndpointUrl(selectedWebhook.triggerKey, API_BASE_URL))} startIcon={copiedKey === "webhook-url" ? <Check className="h-3.5 w-3.5" aria-hidden="true" /> : <Copy className="h-3.5 w-3.5" aria-hidden="true" />}>{copiedKey === "webhook-url" ? "Copied" : "Copy endpoint URL"}</Button><p className="mt-2 text-[11px] leading-5 text-[#9FB1CA]">Requires HMAC-SHA256 signature, timestamp, delivery ID, and event headers. The signing secret is never returned after creation.</p></div>
                      <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-3 text-xs"><span className={labelClass}>Latest delivery</span>{latestDelivery ? <><StatusBadge status={latestDelivery.status} /><p className="mt-2 font-mono text-[11px] text-[#9FB1CA]">{latestDelivery.deliveryId} · {formatTriggerTime(latestDelivery.receivedAt)}</p>{latestDelivery.executionId && <p className="mt-1 text-[#9FB1CA]">Execution #{latestDelivery.executionId}</p>}{latestDelivery.failureReason && <p className="mt-1 text-rose-300">{latestDelivery.failureReason}</p>}</> : <p className="text-[#9FB1CA]">No deliveries recorded for this trigger.</p>}</div>
                    </div>
                  )}

                  {mode === "WEBHOOK" && creatingNew && (
                    <form
                      className="mt-4"
                      onSubmit={(event) => {
                        event.preventDefault();
                        void handleSaveWebhook();
                      }}
                    >
                      <fieldset disabled={readOnly} className="space-y-4">
                        <div className="grid gap-3 sm:grid-cols-2">
                          <label>
                            <span className={labelClass}>Trigger key</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.triggerKey = element;
                              }}
                              aria-label="Webhook trigger key"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.triggerKey)}
                              aria-describedby={validationFailure?.fieldErrors.triggerKey ? triggerFieldErrorId("triggerKey") : undefined}
                              className={`${inputClass} font-mono`}
                              value={webhookForm.triggerKey}
                              onChange={(event) => {
                                setWebhookForm({ ...webhookForm, triggerKey: event.target.value });
                                clearValidationField("triggerKey");
                              }}
                            />
                            <TriggerFieldError field="triggerKey" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>Display name</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.name = element;
                              }}
                              aria-label="Webhook display name"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.name)}
                              aria-describedby={validationFailure?.fieldErrors.name ? triggerFieldErrorId("name") : undefined}
                              className={inputClass}
                              maxLength={120}
                              value={webhookForm.name}
                              onChange={(event) => {
                                setWebhookForm({ ...webhookForm, name: event.target.value });
                                clearValidationField("name");
                              }}
                            />
                            <TriggerFieldError field="name" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>Expected event type</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.eventType = element;
                              }}
                              aria-label="Expected event type"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.eventType)}
                              aria-describedby={validationFailure?.fieldErrors.eventType ? triggerFieldErrorId("eventType") : undefined}
                              className={`${inputClass} font-mono`}
                              value={webhookForm.eventType}
                              onChange={(event) => {
                                setWebhookForm({ ...webhookForm, eventType: event.target.value });
                                clearValidationField("eventType");
                              }}
                            />
                            <TriggerFieldError field="eventType" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>Replay window (seconds)</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.replayWindowSeconds = element;
                              }}
                              aria-label="Replay window seconds"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.replayWindowSeconds)}
                              aria-describedby={validationFailure?.fieldErrors.replayWindowSeconds ? triggerFieldErrorId("replayWindowSeconds") : undefined}
                              type="number"
                              min={30}
                              max={3600}
                              className={inputClass}
                              value={webhookForm.replayWindowSeconds}
                              onChange={(event) => {
                                setWebhookForm({ ...webhookForm, replayWindowSeconds: event.target.value });
                                clearValidationField("replayWindowSeconds");
                              }}
                            />
                            <TriggerFieldError field="replayWindowSeconds" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label className="sm:col-span-2">
                            <span className={labelClass}>Custom signing secret (optional)</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.signingSecret = element;
                              }}
                              aria-label="Custom signing secret"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.signingSecret)}
                              aria-describedby={validationFailure?.fieldErrors.signingSecret ? triggerFieldErrorId("signingSecret") : undefined}
                              type="password"
                              autoComplete="new-password"
                              className={inputClass}
                              placeholder="Leave blank to auto-generate"
                              value={webhookForm.signingSecret}
                              onChange={(event) => {
                                setWebhookForm({ ...webhookForm, signingSecret: event.target.value });
                                clearValidationField("signingSecret");
                              }}
                            />
                            <TriggerFieldError field="signingSecret" errors={validationFailure?.fieldErrors} />
                          </label>
                        </div>
                        <p className="text-[11px] text-[#9FB1CA]">Creating this webhook enables it immediately. The generated secret is shown only once.</p>
                        <div className="flex justify-end border-t border-[#243656] pt-4"><Button type="submit" size="small" variant="contained" disabled={actionBusy} startIcon={<Save className="h-3.5 w-3.5" aria-hidden="true" />}>{actionBusy ? "Creating..." : "Create & enable webhook"}</Button></div>
                      </fieldset>
                    </form>
                  )}

                  {mode === "FORM" && selectedForm && (
                    <div className="mt-4 space-y-4">
                      <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#344D78] bg-[#070E1B] p-3"><StatusBadge status={selectedForm.enabled ? "ACTIVE" : "IDLE"} label={selectedForm.enabled ? "Enabled" : "Disabled"} /><span className="text-[11px] text-[#9FB1CA]">{selectedForm.fields.length} fields</span><span className="grow" />{lifecycleButton("FORM", selectedForm.id, selectedForm.enabled, selectedForm.name)}{deleteButton("FORM", selectedForm.id, selectedForm.name)}</div>
                      <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-3"><span className={labelClass}>Public form URL</span><code className="block break-all font-mono text-[11px] text-[#F7B267]">{buildPublicFormUrl(selectedForm.formKey)}</code><div className="mt-2 flex gap-2"><Button size="small" variant="outlined" onClick={() => void copyText("form-url", buildPublicFormUrl(selectedForm.formKey))} startIcon={copiedKey === "form-url" ? <Check className="h-3.5 w-3.5" aria-hidden="true" /> : <Copy className="h-3.5 w-3.5" aria-hidden="true" />}>{copiedKey === "form-url" ? "Copied" : "Copy public URL"}</Button><Link href={buildPublicFormPath(selectedForm.formKey)} target="_blank" rel="noopener noreferrer" className="inline-flex items-center gap-1 px-2 text-xs text-[#F7B267] hover:underline">Open form <ExternalLink className="h-3 w-3" aria-hidden="true" /></Link></div><p className="mt-2 text-[11px] text-[#9FB1CA]">Submissions require an Idempotency-Key and use the existing durable form dispatcher.</p></div>
                      <div className="rounded-lg border border-[#344D78] bg-[#070E1B] p-3 text-xs"><span className={labelClass}>Latest submission</span>{latestSubmission ? <><StatusBadge status={latestSubmission.status} /><p className="mt-2 font-mono text-[11px] text-[#9FB1CA]">{latestSubmission.submissionKey} · {formatTriggerTime(latestSubmission.submittedAt)}</p>{latestSubmission.executionId && <p className="mt-1 text-[#9FB1CA]">Execution #{latestSubmission.executionId}</p>}{latestSubmission.failureReason && <p className="mt-1 text-rose-300">{latestSubmission.failureReason}</p>}</> : <p className="text-[#9FB1CA]">No submissions recorded for this form.</p>}</div>
                    </div>
                  )}

                  {mode === "FORM" && creatingNew && (
                    <form
                      className="mt-4"
                      onSubmit={(event) => {
                        event.preventDefault();
                        void handleSaveForm();
                      }}
                    >
                      <fieldset disabled={readOnly} className="space-y-4">
                        <div className="grid gap-3 sm:grid-cols-2">
                          <label>
                            <span className={labelClass}>Form key</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.formKey = element;
                              }}
                              aria-label="Form key"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.formKey)}
                              aria-describedby={validationFailure?.fieldErrors.formKey ? triggerFieldErrorId("formKey") : undefined}
                              className={`${inputClass} font-mono`}
                              value={formTriggerForm.formKey}
                              onChange={(event) => {
                                setFormTriggerForm({ ...formTriggerForm, formKey: event.target.value });
                                clearValidationField("formKey");
                              }}
                            />
                            <TriggerFieldError field="formKey" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label>
                            <span className={labelClass}>Display name</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.name = element;
                              }}
                              aria-label="Form display name"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.name)}
                              aria-describedby={validationFailure?.fieldErrors.name ? triggerFieldErrorId("name") : undefined}
                              className={inputClass}
                              value={formTriggerForm.name}
                              onChange={(event) => {
                                setFormTriggerForm({ ...formTriggerForm, name: event.target.value });
                                clearValidationField("name");
                              }}
                            />
                            <TriggerFieldError field="name" errors={validationFailure?.fieldErrors} />
                          </label>
                          <label className="sm:col-span-2">
                            <span className={labelClass}>Description (optional)</span>
                            <input
                              ref={(element) => {
                                fieldInputRefs.current.description = element;
                              }}
                              aria-label="Form description"
                              aria-invalid={Boolean(validationFailure?.fieldErrors.description)}
                              aria-describedby={validationFailure?.fieldErrors.description ? triggerFieldErrorId("description") : undefined}
                              className={inputClass}
                              value={formTriggerForm.description}
                              onChange={(event) => {
                                setFormTriggerForm({ ...formTriggerForm, description: event.target.value });
                                clearValidationField("description");
                              }}
                            />
                            <TriggerFieldError field="description" errors={validationFailure?.fieldErrors} />
                          </label>
                        </div>
                        <div>
                          <div className="mb-2 flex items-center justify-between">
                            <span className={labelClass}>Form fields ({formTriggerForm.fields.length}/50)</span>
                            <Button
                              ref={(element) => {
                                fieldInputRefs.current.fields = element;
                              }}
                              type="button"
                              size="small"
                              variant="outlined"
                              disabled={formTriggerForm.fields.length >= 50}
                              onClick={() => {
                                setFormTriggerForm({
                                  ...formTriggerForm,
                                  fields: [
                                    ...formTriggerForm.fields,
                                    {
                                      name: `field_${formTriggerForm.fields.length + 1}`,
                                      label: `Field ${formTriggerForm.fields.length + 1}`,
                                      type: "text",
                                      required: false,
                                      optionsText: "",
                                    },
                                  ],
                                });
                                clearValidationField("fields");
                              }}
                              startIcon={<Plus className="h-3.5 w-3.5" aria-hidden="true" />}
                            >
                              Add field
                            </Button>
                          </div>
                          <TriggerFieldError field="fields" errors={validationFailure?.fieldErrors} />
                          <div className="space-y-2">
                            {formTriggerForm.fields.map((field, index) => {
                              const nameKey = `fields.${index}.name`;
                              const labelKey = `fields.${index}.label`;
                              const typeKey = `fields.${index}.type`;
                              const optionsKey = `fields.${index}.options`;
                              return (
                                <div key={index} className="grid grid-cols-2 gap-2 rounded-lg border border-[#344D78] bg-[#070E1B] p-3 sm:grid-cols-6">
                                  <div>
                                    <input
                                      ref={(element) => {
                                        fieldInputRefs.current[nameKey] = element;
                                      }}
                                      aria-label={`Field ${index + 1} name`}
                                      aria-invalid={Boolean(validationFailure?.fieldErrors[nameKey])}
                                      aria-describedby={validationFailure?.fieldErrors[nameKey] ? triggerFieldErrorId(nameKey) : undefined}
                                      className={inputClass}
                                      value={field.name}
                                      onChange={(event) => {
                                        setFormTriggerForm({
                                          ...formTriggerForm,
                                          fields: formTriggerForm.fields.map((item, itemIndex) => itemIndex === index ? { ...item, name: event.target.value } : item),
                                        });
                                        clearValidationField(nameKey);
                                      }}
                                    />
                                    <TriggerFieldError field={nameKey} errors={validationFailure?.fieldErrors} />
                                  </div>
                                  <div>
                                    <input
                                      ref={(element) => {
                                        fieldInputRefs.current[labelKey] = element;
                                      }}
                                      aria-label={`Field ${index + 1} label`}
                                      aria-invalid={Boolean(validationFailure?.fieldErrors[labelKey])}
                                      aria-describedby={validationFailure?.fieldErrors[labelKey] ? triggerFieldErrorId(labelKey) : undefined}
                                      className={inputClass}
                                      value={field.label}
                                      onChange={(event) => {
                                        setFormTriggerForm({
                                          ...formTriggerForm,
                                          fields: formTriggerForm.fields.map((item, itemIndex) => itemIndex === index ? { ...item, label: event.target.value } : item),
                                        });
                                        clearValidationField(labelKey);
                                      }}
                                    />
                                    <TriggerFieldError field={labelKey} errors={validationFailure?.fieldErrors} />
                                  </div>
                                  <div>
                                    <select
                                      ref={(element) => {
                                        fieldInputRefs.current[typeKey] = element;
                                      }}
                                      aria-label={`Field ${index + 1} type`}
                                      aria-invalid={Boolean(validationFailure?.fieldErrors[typeKey])}
                                      aria-describedby={validationFailure?.fieldErrors[typeKey] ? triggerFieldErrorId(typeKey) : undefined}
                                      className={inputClass}
                                      value={field.type}
                                      onChange={(event) => {
                                        setFormTriggerForm({
                                          ...formTriggerForm,
                                          fields: formTriggerForm.fields.map((item, itemIndex) => itemIndex === index ? { ...item, type: event.target.value } : item),
                                        });
                                        clearValidationField(typeKey);
                                        clearValidationField(optionsKey);
                                      }}
                                    >
                                      <option value="text">text</option>
                                      <option value="email">email</option>
                                      <option value="number">number</option>
                                      <option value="boolean">boolean</option>
                                      <option value="select">select</option>
                                    </select>
                                    <TriggerFieldError field={typeKey} errors={validationFailure?.fieldErrors} />
                                  </div>
                                  <label className="flex items-center gap-2 text-xs text-[#9FB1CA]"><input type="checkbox" className="accent-[#F59E3F]" checked={field.required} onChange={(event) => setFormTriggerForm({ ...formTriggerForm, fields: formTriggerForm.fields.map((item, itemIndex) => itemIndex === index ? { ...item, required: event.target.checked } : item) })} />Required</label>
                                  <button
                                    type="button"
                                    aria-label={`Remove field ${index + 1}`}
                                    disabled={formTriggerForm.fields.length <= 1}
                                    className="rounded border border-rose-500/30 p-2 text-rose-300 disabled:opacity-40"
                                    onClick={() => {
                                      setFormTriggerForm({ ...formTriggerForm, fields: formTriggerForm.fields.filter((_, itemIndex) => itemIndex !== index) });
                                      setValidationFailure(null);
                                    }}
                                  >
                                    <Trash2 className="h-4 w-4" aria-hidden="true" />
                                  </button>
                                  {field.type === "select" && (
                                    <div className="col-span-2 sm:col-span-6">
                                      <input
                                        ref={(element) => {
                                          fieldInputRefs.current[optionsKey] = element;
                                        }}
                                        aria-label={`Field ${index + 1} options`}
                                        aria-invalid={Boolean(validationFailure?.fieldErrors[optionsKey])}
                                        aria-describedby={validationFailure?.fieldErrors[optionsKey] ? triggerFieldErrorId(optionsKey) : undefined}
                                        className={inputClass}
                                        placeholder="Comma-separated options"
                                        value={field.optionsText}
                                        onChange={(event) => {
                                          setFormTriggerForm({
                                            ...formTriggerForm,
                                            fields: formTriggerForm.fields.map((item, itemIndex) => itemIndex === index ? { ...item, optionsText: event.target.value } : item),
                                          });
                                          clearValidationField(optionsKey);
                                        }}
                                      />
                                      <TriggerFieldError field={optionsKey} errors={validationFailure?.fieldErrors} />
                                    </div>
                                  )}
                                </div>
                              );
                            })}
                          </div>
                        </div>
                        <p className="text-[11px] text-[#9FB1CA]">Creating this form enables it immediately and publishes its hosted submission page.</p>
                        <div className="flex justify-end border-t border-[#243656] pt-4"><Button type="submit" size="small" variant="contained" disabled={actionBusy} startIcon={<Save className="h-3.5 w-3.5" aria-hidden="true" />}>{actionBusy ? "Creating..." : "Create & enable form"}</Button></div>
                      </fieldset>
                    </form>
                  )}
                </section>
              </>
            )}
            {workflowId && (
              <div className="mt-4">
                <HttpSyncTriggerPanel workflowId={workflowId} />
              </div>
            )}
          </div>
        </div>
      </Drawer>

      <Dialog open={pendingNavigation !== null} onClose={() => setPendingNavigation(null)} maxWidth="xs" fullWidth aria-labelledby="trigger-unsaved-title">
        <div className="bg-[#0C1628] p-5"><h2 id="trigger-unsaved-title" className="text-sm font-semibold">Discard unsaved trigger changes?</h2><p className="mt-2 text-xs leading-5 text-[#9FB1CA]">Your edits have not been saved. Continue only if you want to discard them.</p><div className="mt-4 flex justify-end gap-2"><Button variant="outlined" onClick={() => setPendingNavigation(null)}>Keep editing</Button><Button variant="contained" color="error" onClick={confirmNavigation}>Discard & continue</Button></div></div>
      </Dialog>

      <Dialog open={lifecycleConfirmation !== null} onClose={() => !actionBusy && setLifecycleConfirmation(null)} maxWidth="xs" fullWidth aria-labelledby="trigger-lifecycle-title">
        <div className="bg-[#0C1628] p-5"><h2 id="trigger-lifecycle-title" className="text-sm font-semibold">{lifecycleConfirmation?.enable ? "Enable" : "Disable"} {lifecycleConfirmation?.name}?</h2><p className="mt-2 text-xs leading-5 text-[#9FB1CA]">{lifecycleConfirmation?.enable ? "New events or scheduled fires can start real workflow executions." : "New events or scheduled fires will be rejected or suppressed according to this trigger's existing contract. Existing executions are unaffected."}</p><div className="mt-4 flex justify-end gap-2"><Button variant="outlined" disabled={actionBusy} onClick={() => setLifecycleConfirmation(null)}>Cancel</Button><Button variant="contained" disabled={actionBusy} onClick={() => void handleLifecycle()}>{actionBusy ? "Updating..." : lifecycleConfirmation?.enable ? "Enable trigger" : "Disable trigger"}</Button></div></div>
      </Dialog>

      <Dialog open={deleteConfirmation !== null} onClose={() => !actionBusy && setDeleteConfirmation(null)} maxWidth="xs" fullWidth aria-labelledby="trigger-delete-title">
        <div className="bg-[#0C1628] p-5">
          <h2 id="trigger-delete-title" className="text-sm font-semibold">Delete {deleteConfirmation?.name}?</h2>
          <p className="mt-2 text-xs leading-5 text-[#9FB1CA]">
            {deleteConfirmation?.type === "SCHEDULE"
              ? "Deleting removes the schedule and stops future fires. Existing schedule dispatch history is retained and already-started executions continue."
              : deleteConfirmation?.type === "WEBHOOK"
                ? "Deleting removes the webhook and its delivery history. Future deliveries to this trigger key are rejected and the signing secret stays unrecoverable."
                : "Deleting removes the hosted form and its submission history. The public form URL stops accepting submissions."}
          </p>
          <div className="mt-4 flex justify-end gap-2">
            <Button variant="outlined" disabled={actionBusy} onClick={() => setDeleteConfirmation(null)}>Cancel</Button>
            <Button variant="contained" color="error" disabled={actionBusy} onClick={() => void handleDelete()}>{actionBusy ? "Deleting..." : "Delete trigger"}</Button>
          </div>
        </div>
      </Dialog>
    </>
  );
}
