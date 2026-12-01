/**
 * OrynX Design System Tokens
 *
 * Graphite + Teal + Warm Amber infrastructure-oriented palette:
 * restrained neutral surfaces, crisp borders, high-contrast typography,
 * and semantically distinct operational statuses.
 */

export const orynxTokens = {
  color: {
    // Canvas & Surfaces (Graphite)
    canvas: "#111418",
    surface: "#161A1F",
    surfaceElevated: "#20252B",
    surfaceOverlay: "#272D34",
    surfaceHover: "#272D34",
    surfaceActive: "#2D343C",

    // Borders
    borderSubtle: "#252A31",
    borderDefault: "#30363D",
    borderStrong: "#414850",
    borderFocus: "rgba(58, 163, 148, 0.7)",

    // Text Hierarchy
    textPrimary: "#E6E8EB",
    textSecondary: "#9AA3AD",
    textMuted: "#737D88",
    textDisabled: "#525B66",

    // Primary Brand Accent (Restrained Infrastructure Teal)
    accent: "#2F8F83",
    accentHover: "#3AA394",
    accentText: "#4FB8A9",
    accentMuted: "rgba(47, 143, 131, 0.14)",
    accentBorder: "rgba(47, 143, 131, 0.42)",

    // Semantic Statuses
    success: "#3D9970",
    successText: "#5CC293",
    successMuted: "rgba(61, 153, 112, 0.14)",
    successBorder: "rgba(61, 153, 112, 0.35)",

    info: "#5C85A6",
    infoText: "#7BA6C9",
    infoMuted: "rgba(92, 133, 166, 0.14)",
    infoBorder: "rgba(92, 133, 166, 0.35)",

    warning: "#D6A35D",
    warningText: "#E4B87A",
    warningMuted: "rgba(214, 163, 93, 0.14)",
    warningBorder: "rgba(214, 163, 93, 0.35)",

    error: "#D96C6C",
    errorText: "#E88B8B",
    errorMuted: "rgba(217, 108, 108, 0.14)",
    errorBorder: "rgba(217, 108, 108, 0.35)",

    neutral: "#737D88",
    neutralText: "#9AA3AD",
    neutralMuted: "rgba(115, 125, 136, 0.14)",
    neutralBorder: "#414850",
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
    overlay: "0 16px 40px -8px rgba(0, 0, 0, 0.65), 0 0 0 1px #30363D",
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
