import AppShell from "@/components/shell/AppShell";
import AgentRegistryView from "@/components/agents/AgentRegistryView";

export default function AgentsPage() {
  return (
    <AppShell>
      <AgentRegistryView />
    </AppShell>
  );
}
