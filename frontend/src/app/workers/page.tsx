import AppShell from "@/components/shell/AppShell";
import WorkersDashboardView from "@/components/workers/WorkersDashboardView";

export default function WorkersPage() {
  return (
    <AppShell>
      <WorkersDashboardView />
    </AppShell>
  );
}
