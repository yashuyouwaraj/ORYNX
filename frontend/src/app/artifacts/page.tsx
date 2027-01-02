import { Suspense } from "react";
import ArtifactsView from "@/components/artifacts/ArtifactsView";

export default function ArtifactsPage() {
  return (
    <Suspense fallback={<div className="min-h-screen bg-[#070E1B]" />}>
      <ArtifactsView />
    </Suspense>
  );
}
