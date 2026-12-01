import ScheduleDetailView from "@/components/schedules/ScheduleDetailView";

export default async function ScheduleDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = await params;
  return <ScheduleDetailView rawScheduleId={id} />;
}
