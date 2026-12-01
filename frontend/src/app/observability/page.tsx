import { Suspense } from "react";

import ObservabilityConsole from "@/components/ObservabilityConsole";

export default function ObservabilityPage() {
  return (
    <Suspense
      fallback={
        <main className="flex min-h-screen items-center justify-center bg-[#111418] p-8 text-xs text-zinc-400">
          Loading observability console...
        </main>
      }
    >
      <ObservabilityConsole />
    </Suspense>
  );
}
