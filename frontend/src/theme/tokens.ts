/**
 * OrynX Design System Tokens
 *
 * Dark-first, Linear-inspired engineering precision with restrained surfaces,
 * hairline borders, semantic operational statuses, and tabular numeric clarity.
 */

export const orynxTokens = {
  color: {
    // Canvas & Surfaces
    canvas: "#090A0D",
    surface: "#0F1116",
    surfaceElevated: "#161922",
    surfaceOverlay: "#1C202B",
    surfaceHover: "#1D212D",
    surfaceActive: "#232838",

    // Borders
    borderSubtle: "rgba(255, 255, 255, 0.06)",
    borderDefault: "rgba(255, 255, 255, 0.09)",
    borderStrong: "rgba(255, 255, 255, 0.16)",
    borderFocus: "rgba(110, 123, 242, 0.65)",

    // Text Hierarchy
    textPrimary: "#EDEDEF",
    textSecondary: "#9CA3AF",
    textMuted: "#6B7280",
    textDisabled: "#4B5563",

    // Primary Brand Accent (OrynX Indigo)
    accent: "#5E6AD2",
    accentHover: "#6E7BF2",
    accentMuted: "rgba(94, 106, 210, 0.14)",
    accentBorder: "rgba(94, 106, 210, 0.36)",

    // Semantic Statuses
    success: "#22C55E",
    successText: "#4ADE80",
    successMuted: "rgba(34, 197, 94, 0.12)",
    successBorder: "rgba(34, 197, 94, 0.28)",

    info: "#06B6D4",
    infoText: "#22D3EE",
    infoMuted: "rgba(6, 182, 212, 0.12)",
    infoBorder: "rgba(6, 182, 212, 0.28)",

    warning: "#F59E0B",
    warningText: "#FBBF24",
    warningMuted: "rgba(245, 158, 11, 0.12)",
    warningBorder: "rgba(245, 158, 11, 0.28)",

    error: "#EF4444",
    errorText: "#F87171",
    errorMuted: "rgba(239, 68, 68, 0.12)",
    errorBorder: "rgba(239, 68, 68, 0.28)",

    neutral: "#71717A",
    neutralText: "#A1A1AA",
    neutralMuted: "rgba(113, 113, 122, 0.14)",
    neutralBorder: "rgba(113, 113, 122, 0.28)",
  },

  typography: {
    fontSans: "var(--font-geist-sans), -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif",
    fontMono: "var(--font-geist-mono), ui-monospace, SFMono-Regular, Menlo, monospace",
    sizes: {
      pageTitle: "1.25rem", // 20px
      sectionTitle: "0.875rem", // 14px
      body: "0.8125rem", // 13px
      bodyLarge: "0.875rem", // 14px
      meta: "0.75rem", // 12px
      micro: "0.6875rem", // 11px
    },
  },

  spacing: {
    sidebarExpanded: 228,
    sidebarCollapsed: 56,
    headerHeight: 48,
    pagePaddingX: 24,
    pagePaddingY: 20,
    contentMaxWidth: 1440,
  },

  radius: {
    xs: 4,
    sm: 6,
    md: 8,
    lg: 10,
  },

  shadow: {
    none: "none",
    subtle: "0 1px 2px 0 rgba(0, 0, 0, 0.4)",
    overlay: "0 16px 40px -8px rgba(0, 0, 0, 0.65), 0 0 0 1px rgba(255, 255, 255, 0.08)",
  },

  motion: {
    durationFast: 0.12,
    durationNormal: 0.2,
    durationSlow: 0.28,
    easeOut: "power2.out",
    easeInOut: "power2.inOut",
  },
} as const;

export type OrynXTokens = typeof orynxTokens;
