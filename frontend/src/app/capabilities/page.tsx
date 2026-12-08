import { Suspense } from "react";
import CapabilitiesView from "@/components/capabilities/CapabilitiesView";

export default function CapabilitiesPage() {
  return (
    <Suspense fallback={<div className="min-h-screen bg-[#070E1B]" />}>
      <CapabilitiesView />
    </Suspense>
  );
}
