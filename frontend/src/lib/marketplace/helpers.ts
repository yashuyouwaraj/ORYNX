export function trustTierLabel(tier: string): string {
  switch (tier.toUpperCase()) {
    case "VERIFIED":
      return "Verified";
    case "ORG_PRIVATE":
      return "Org Private";
    default:
      return "Untrusted";
  }
}

export function formatResolutionChain(chain: string[]): string {
  return chain.length > 0 ? chain.join(" -> ") : "No resolution chain available";
}
