import { Suspense } from "react";
import MarketplaceView from "@/components/marketplace/MarketplaceView";

export default function MarketplacePage() {
  return (
    <Suspense fallback={<div className="min-h-screen bg-[#070E1B]" />}>
      <MarketplaceView />
    </Suspense>
  );
}
