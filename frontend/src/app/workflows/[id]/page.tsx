import WorkflowDetailView from "@/components/workflow-detail/WorkflowDetailView";

export default async function WorkflowDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = await params;
  return <WorkflowDetailView rawWorkflowId={id} />;
}
