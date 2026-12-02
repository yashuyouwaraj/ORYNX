import AppShell from "@/components/shell/AppShell";
import WebhookTriggersView from "@/components/webhooks/WebhookTriggersView";

export default function WebhooksPage() {
  return (
    <AppShell>
      <WebhookTriggersView />
    </AppShell>
  );
}
