import AppShell from "@/components/shell/AppShell";
import OrganizationView from "@/components/organization/OrganizationView";
import GitHubConnectionsView from "@/components/github/GitHubConnectionsView";
import GitHubTriggerConfigView from "@/components/github/GitHubTriggerConfigView";
import GitHubDeliveryHistoryView from "@/components/github/GitHubDeliveryHistoryView";

export default function OrganizationPage() {
  return (
    <AppShell>
      <OrganizationView />
      <GitHubConnectionsView />
      <GitHubTriggerConfigView />
      <GitHubDeliveryHistoryView />
    </AppShell>
  );
}
