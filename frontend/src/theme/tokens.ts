/**
 * OrynX Design System Tokens
 *
 * Deep Navy + Warm Amber + Restrained Blue infrastructure palette:
 * deep navy surfaces, crisp blue-slate borders, high-contrast off-white typography,
 * warm amber primary actions/selection, and distinct semantic statuses.
 */

export const orynxTokens = {
  color: {
    // Canvas & Surfaces (Deep Navy)
    canvas: "#070E1B",
    surface: "#0C1628",
    surfaceElevated: "#12203A",
    surfaceOverlay: "#182948",
    surfaceHover: "#182948",
    surfaceActive: "#1E3256",

    // Borders
    borderSubtle: "#1B2B48",
    borderDefault: "#243656",
    borderStrong: "#344D78",
    borderFocus: "rgba(245, 158, 63, 0.7)",

    // Text Hierarchy
    textPrimary: "#F1F5FA",
    textSecondary: "#9FB1CA",
    textMuted: "#7489A8",
    textDisabled: "#506382",

    // Primary Brand Accent (Warm Amber)
    accent: "#F59E3F",
    accentHover: "#FFA94D",
    accentText: "#F7B267",
    accentMuted: "rgba(245, 158, 63, 0.14)",
    accentBorder: "rgba(245, 158, 63, 0.45)",

    // Semantic Statuses (kept distinct from brand amber)
    success: "#2FA376",
    successText: "#56CFA0",
    successMuted: "rgba(47, 163, 118, 0.14)",
    successBorder: "rgba(47, 163, 118, 0.38)",

    info: "#4C82D8",
    infoText: "#7AA8F0",
    infoMuted: "rgba(76, 130, 216, 0.14)",
    infoBorder: "rgba(76, 130, 216, 0.38)",

    warning: "#E0A94B",
    warningText: "#F0C674",
    warningMuted: "rgba(224, 169, 75, 0.14)",
    warningBorder: "rgba(224, 169, 75, 0.38)",

    error: "#E06C75",
    errorText: "#F28F97",
    errorMuted: "rgba(224, 108, 117, 0.14)",
    errorBorder: "rgba(224, 108, 117, 0.38)",

    neutral: "#7489A8",
    neutralText: "#9FB1CA",
    neutralMuted: "rgba(116, 137, 168, 0.14)",
    neutralBorder: "#344D78",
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
    subtle: "0 1px 2px 0 rgba(0, 0, 0, 0.45)",
    overlay: "0 18px 44px -8px rgba(3, 7, 15, 0.72), 0 0 0 1px #243656",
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
