"use client";

import { useState, type ReactNode } from "react";

export interface StepItem {
  id: string;
  title: string;
  subtitle: string;
  detail: string;
  icon?: ReactNode;
}

export interface StepperProps {
  steps: StepItem[];
  className?: string;
}

export function Stepper({ steps, className = "" }: StepperProps) {
  const [activeIdx, setActiveIdx] = useState(0);
  const activeStep = steps[activeIdx] ?? steps[0];

  return (
    <div className={`rounded-xl border border-[#243656] bg-[#0C1628] p-5 ${className}`}>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-4">
        {steps.map((step, idx) => {
          const active = idx === activeIdx;
          return (
            <button
              key={step.id}
              type="button"
              onClick={() => setActiveIdx(idx)}
              className={`flex cursor-pointer flex-col items-start rounded-lg border p-3.5 text-left transition-colors ${
                active
                  ? "border-[#F59E3F]/60 bg-[#182948]"
                  : "border-[#243656] bg-[#12203A]/50 hover:border-[#344D78]"
              }`}
            >
              <div className="flex w-full items-center justify-between gap-2">
                <span className="font-mono text-[11px] font-semibold text-[#F59E3F]">
                  0{idx + 1}
                </span>
                {step.icon && <span className="text-[#9FB1CA]">{step.icon}</span>}
              </div>
              <p className="mt-2 text-sm font-semibold text-[#F1F5FA]">{step.title}</p>
              <p className="mt-0.5 text-xs text-[#9FB1CA]">{step.subtitle}</p>
            </button>
          );
        })}
      </div>
      {activeStep && (
        <div className="mt-4 flex items-center justify-between gap-4 rounded-lg border border-[#243656] bg-[#070E1B]/70 px-4 py-3 text-xs text-[#9FB1CA]">
          <span>{activeStep.detail}</span>
          <span className="shrink-0 font-mono text-[11px] text-[#F59E3F]">
            Step {activeIdx + 1}/{steps.length}
          </span>
        </div>
      )}
    </div>
  );
}
