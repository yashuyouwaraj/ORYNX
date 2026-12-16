"use client";

export interface PillNavItem<T extends string = string> {
  id: T;
  label: string;
  count?: number;
}

export interface PillNavProps<T extends string = string> {
  items: PillNavItem<T>[];
  activeId: T;
  onChange: (id: T) => void;
  className?: string;
}

export function PillNav<T extends string = string>({
  items,
  activeId,
  onChange,
  className = "",
}: PillNavProps<T>) {
  return (
    <div
      role="tablist"
      className={`inline-flex flex-wrap items-center gap-1 rounded-lg border border-[#243656] bg-[#0C1628] p-1 ${className}`}
    >
      {items.map((item) => {
        const active = item.id === activeId;
        return (
          <button
            key={item.id}
            type="button"
            role="tab"
            aria-selected={active}
            onClick={() => onChange(item.id)}
            className={`inline-flex cursor-pointer items-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-colors ${
              active
                ? "bg-[#182948] text-[#F59E3F] shadow-sm"
                : "text-[#9FB1CA] hover:bg-[#12203A] hover:text-[#F1F5FA]"
            }`}
          >
            <span>{item.label}</span>
            {item.count !== undefined && (
              <span className="rounded bg-[#070E1B] px-1.5 py-0.5 font-mono text-[10px] tabular-nums text-[#7489A8]">
                {item.count}
              </span>
            )}
          </button>
        );
      })}
    </div>
  );
}
