"use client";

import Link from "next/link";
import type { ReactNode } from "react";
import { ChevronRight } from "lucide-react";
import { FadeContent } from "@/components/reactbits";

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
    <FadeContent yOffset={6} duration={260}>
      <div className="flex flex-col gap-3 border-b border-[#1B2B48] pb-4 sm:flex-row sm:items-center sm:justify-between">
      <div className="min-w-0">
        {breadcrumbs && breadcrumbs.length > 0 && (
          <nav
            aria-label="Breadcrumb"
            className="mb-1 flex items-center gap-1 text-xs text-[#7489A8]"
          >
            {breadcrumbs.map((item, idx) => (
              <span key={`${item.label}-${idx}`} className="flex items-center gap-1">
                {idx > 0 && (
                  <ChevronRight
                    aria-hidden="true"
                    className="h-3 w-3 text-[#506382]"
                  />
                )}
                {item.href ? (
                  <Link
                    href={item.href}
                    className="transition-colors hover:text-[#F1F5FA]"
                  >
                    {item.label}
                  </Link>
                ) : (
                  <span className="text-[#9FB1CA]">{item.label}</span>
                )}
              </span>
            ))}
          </nav>
        )}

        <h1 className="truncate text-xl font-semibold tracking-[-0.02em] text-[#F1F5FA]">
          {title}
        </h1>
        {subtitle && (
          <p className="mt-0.5 text-[13px] leading-5 text-[#9FB1CA]">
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
    </FadeContent>
  );
}
