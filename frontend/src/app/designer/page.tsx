import { Suspense } from "react";
import WorkflowDesigner from "@/components/designer/WorkflowDesigner";

export default function DesignerPage() {
  return (
    <Suspense fallback={<div className="min-h-screen bg-[#070E1B]" />}>
      <WorkflowDesigner />
    </Suspense>
  );
}
