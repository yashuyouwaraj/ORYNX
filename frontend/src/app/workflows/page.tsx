import AppShell from "@/components/shell/AppShell";
import WorkflowManagementView from "@/components/workflows/WorkflowManagementView";

export default function WorkflowsPage() {
  return (
    <AppShell>
      <WorkflowManagementView />
    </AppShell>
  );
}
