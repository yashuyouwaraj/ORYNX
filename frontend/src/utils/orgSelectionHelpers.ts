import type { MyEnterpriseOrg } from "@/types/enterprise";

export interface OrgSelectionState {
  activeOrgs: MyEnterpriseOrg[];
  selectedOrgKey: string;
  requiresSelection: boolean;
}

/**
 * Pure helper for organization selection across workflow/mission creation flows.
 * Auto-selects when exactly one ACTIVE org exists; requires explicit selection
 * when multiple ACTIVE orgs exist; never permits selecting a SUSPENDED org.
 */
export function resolveOrgSelectionState(
  orgs: MyEnterpriseOrg[],
  currentOrgKey: string,
): OrgSelectionState {
  const activeOrgs = orgs.filter((o) => o.status === "ACTIVE");
  const trimmedCurrent = currentOrgKey.trim();
  const currentIsActive =
    trimmedCurrent.length > 0 &&
    activeOrgs.some((o) => o.orgKey === trimmedCurrent);

  if (currentIsActive) {
    return {
      activeOrgs,
      selectedOrgKey: trimmedCurrent,
      requiresSelection: activeOrgs.length > 1,
    };
  }
  if (activeOrgs.length === 1) {
    return {
      activeOrgs,
      selectedOrgKey: activeOrgs[0].orgKey,
      requiresSelection: false,
    };
  }
  return {
    activeOrgs,
    selectedOrgKey: "",
    requiresSelection: activeOrgs.length > 1,
  };
}

/**
 * Validates organization context right before workflow/mission creation.
 * Returns null when valid, or a clear user-facing error message otherwise.
 */
export function validateOrgSelectionForCreate(
  orgs: MyEnterpriseOrg[],
  selectedOrgKey: string,
): string | null {
  const activeOrgs = orgs.filter((o) => o.status === "ACTIVE");
  const trimmed = selectedOrgKey.trim();

  if (activeOrgs.length === 0) {
    if (trimmed.length > 0) {
      const found = orgs.find((o) => o.orgKey === trimmed);
      if (found && found.status !== "ACTIVE") {
        return `Organization "${found.displayName}" is suspended and cannot own new workflows.`;
      }
      return "Selected organization is not available for your account.";
    }
    return null;
  }

  if (trimmed.length === 0) {
    if (activeOrgs.length > 1) {
      return "Select an active organization before creating this workflow.";
    }
    return null;
  }

  const match = orgs.find((o) => o.orgKey === trimmed);
  if (!match) {
    return "Selected organization is not available for your account.";
  }
  if (match.status !== "ACTIVE") {
    return `Organization "${match.displayName}" is suspended and cannot own new workflows.`;
  }
  return null;
}

export function formatOrgErrorMessage(err: unknown, fallback: string): string {
  const status = (err as { status?: number })?.status;
  const msg = err instanceof Error ? err.message : fallback;
  if (status === 401) {
    return "Session unauthorized or expired (401). Sign in again and retry.";
  }
  if (status === 403) {
    return msg || "Access denied (403). You are not an active member of the selected organization.";
  }
  if (msg.toLowerCase().includes("suspended")) {
    return msg;
  }
  if (msg.toLowerCase().includes("multiple active organizations")) {
    return "Select an active organization before creating this workflow.";
  }
  return msg || fallback;
}
