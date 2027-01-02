import { Suspense } from "react";
import WorldGlobeView from "@/components/intelligence/WorldGlobeView";

export default function IntelligencePage() {
  return (
    <Suspense fallback={<div className="min-h-screen bg-[#070E1B]" />}>
      <WorldGlobeView />
    </Suspense>
  );
}
