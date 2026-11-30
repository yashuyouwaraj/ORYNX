import { Suspense } from "react";

import ObservabilityConsole from "@/components/ObservabilityConsole";

export default function ObservabilityPage() {
  return (
    <Suspense
      fallback={
        <main className="min-h-screen bg-[#080808] p-8 text-sm text-zinc-400">
          Loading observability console...
        </main>
      }
    >
      <ObservabilityConsole />
    </Suspense>
  );
}
