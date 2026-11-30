"use client";

import Link from "next/link";
import type { ReactNode } from "react";
import { ChevronRight } from "lucide-react";

export interface BreadcrumbItem {
  label: string;
  href?: string;
}

export interface PageHeaderProps {
  title: string;
  subtitle?: string;
  breadcrumbs?: BreadcrumbItem[];
  actions?: ReactNode;
}

export function PageHeader({
  title,
  subtitle,
  breadcrumbs,
  actions,
}: PageHeaderProps) {
  return (
    <div className="flex flex-col gap-3 border-b border-white/[0.06] pb-4 sm:flex-row sm:items-center sm:justify-between">
      <div className="min-w-0">
        {breadcrumbs && breadcrumbs.length > 0 && (
          <nav
            aria-label="Breadcrumb"
            className="mb-1 flex items-center gap-1 text-xs text-zinc-500"
          >
            {breadcrumbs.map((item, idx) => (
              <span key={`${item.label}-${idx}`} className="flex items-center gap-1">
                {idx > 0 && (
                  <ChevronRight
                    aria-hidden="true"
                    className="h-3 w-3 text-zinc-600"
                  />
                )}
                {item.href ? (
                  <Link
                    href={item.href}
                    className="transition-colors hover:text-zinc-200"
                  >
                    {item.label}
                  </Link>
                ) : (
                  <span className="text-zinc-400">{item.label}</span>
                )}
              </span>
            ))}
          </nav>
        )}

        <h1 className="truncate text-xl font-semibold tracking-[-0.02em] text-[#EDEDEF]">
          {title}
        </h1>
        {subtitle && (
          <p className="mt-0.5 text-[13px] leading-5 text-zinc-400">
            {subtitle}
          </p>
        )}
      </div>

      {actions && (
        <div className="flex shrink-0 flex-wrap items-center gap-2">
          {actions}
        </div>
      )}
    </div>
  );
}
