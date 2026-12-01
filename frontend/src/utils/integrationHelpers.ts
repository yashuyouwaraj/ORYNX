import type {
  IntegrationAvailability,
  IntegrationCapability,
  IntegrationCategory,
} from "@/types/integration";

export function filterIntegrations(
  items: IntegrationCapability[],
  search: string,
  category: IntegrationCategory | "ALL",
  availability: IntegrationAvailability | "ALL",
): IntegrationCapability[] {
  const q = search.trim().toLowerCase();
  return items.filter((item) => {
    if (category !== "ALL" && item.category !== category) return false;
    if (availability !== "ALL" && item.availability !== availability) {
      return false;
    }
    if (!q) return true;
    return (
      item.name.toLowerCase().includes(q) ||
      item.description.toLowerCase().includes(q) ||
      item.category.toLowerCase().includes(q) ||
      item.capabilityType.toLowerCase().includes(q) ||
      item.availability.toLowerCase().includes(q)
    );
  });
}

export function isOperationalAvailability(
  availability: IntegrationAvailability,
): boolean {
  return (
    availability === "Available" ||
    availability === "Configurable" ||
    availability === "Supported via HTTP"
  );
}

export function summarizeIntegrationCatalog(items: IntegrationCapability[]): {
  total: number;
  operational: number;
  planned: number;
  notImplemented: number;
} {
  let operational = 0;
  let planned = 0;
  let notImplemented = 0;

  for (const item of items) {
    if (isOperationalAvailability(item.availability)) {
      operational++;
    } else if (item.availability === "Planned") {
      planned++;
    } else {
      notImplemented++;
    }
  }

  return {
    total: items.length,
    operational,
    planned,
    notImplemented,
  };
}
