"use client";

import { createTheme } from "@mui/material/styles";
import { orynxTokens } from "@/theme/tokens";

const { color, typography, radius, shadow } = orynxTokens;

/**
 * Customized OrynX Material UI Theme.
 * Retains MUI accessibility, keyboard navigation, and focus management
 * while replacing default Material visuals with OrynX's Linear-inspired design tokens.
 */
export const orynxTheme = createTheme({
  palette: {
    mode: "dark",
    background: {
      default: color.canvas,
      paper: color.surface,
    },
    primary: {
      main: color.accent,
      light: color.accentHover,
      dark: "#D98226",
      contrastText: "#070E1B",
    },
    secondary: {
      main: color.info,
      light: color.infoText,
      contrastText: "#070E1B",
    },
    success: {
      main: color.success,
      light: color.successText,
    },
    warning: {
      main: color.warning,
      light: color.warningText,
    },
    error: {
      main: color.error,
      light: color.errorText,
    },
    info: {
      main: color.info,
      light: color.infoText,
    },
    text: {
      primary: color.textPrimary,
      secondary: color.textSecondary,
      disabled: color.textDisabled,
    },
    divider: color.borderDefault,
    action: {
      hover: color.surfaceHover,
      selected: color.surfaceActive,
      disabled: color.textDisabled,
      focus: color.accentMuted,
    },
  },
  shape: {
    borderRadius: radius.sm,
  },
  typography: {
    fontFamily: typography.fontSans,
    fontSize: 13,
    h1: {
      fontSize: typography.sizes.pageTitle,
      fontWeight: 600,
      letterSpacing: "-0.02em",
      lineHeight: 1.3,
    },
    h2: {
      fontSize: typography.sizes.sectionTitle,
      fontWeight: 600,
      letterSpacing: "-0.01em",
      lineHeight: 1.4,
    },
    body1: {
      fontSize: typography.sizes.bodyLarge,
      lineHeight: 1.5,
    },
    body2: {
      fontSize: typography.sizes.body,
      lineHeight: 1.5,
    },
    caption: {
      fontSize: typography.sizes.meta,
      color: color.textSecondary,
      lineHeight: 1.4,
    },
    button: {
      textTransform: "none",
      fontWeight: 500,
      fontSize: typography.sizes.body,
      letterSpacing: "-0.005em",
    },
  },
  components: {
    MuiCssBaseline: {
      styleOverrides: {
        body: {
          backgroundColor: color.canvas,
          color: color.textPrimary,
          fontFamily: typography.fontSans,
        },
      },
    },
    MuiButtonBase: {
      defaultProps: {
        disableRipple: true,
      },
    },
    MuiButton: {
      defaultProps: {
        disableElevation: true,
        size: "small",
      },
      styleOverrides: {
        root: {
          borderRadius: radius.sm,
          padding: "5px 12px",
          minHeight: 30,
          transition: "background-color 140ms ease, border-color 140ms ease, color 140ms ease",
          "&:focus-visible": {
            outline: `2px solid ${color.borderFocus}`,
            outlineOffset: 1,
          },
        },
        contained: {
          "&.MuiButton-containedPrimary": {
            backgroundColor: color.accent,
            color: "#070E1B",
            fontWeight: 600,
            border: `1px solid ${color.accentBorder}`,
            "&:hover": {
              backgroundColor: color.accentHover,
            },
          },
        },
        outlined: {
          borderColor: color.borderDefault,
          color: color.textPrimary,
          backgroundColor: color.surface,
          "&:hover": {
            borderColor: color.borderStrong,
            backgroundColor: color.surfaceHover,
          },
        },
        text: {
          color: color.textSecondary,
          "&:hover": {
            color: color.textPrimary,
            backgroundColor: color.surfaceHover,
          },
        },
      },
    },
    MuiIconButton: {
      defaultProps: {
        size: "small",
      },
      styleOverrides: {
        root: {
          borderRadius: radius.sm,
          color: color.textSecondary,
          transition: "background-color 140ms ease, color 140ms ease",
          "&:hover": {
            color: color.textPrimary,
            backgroundColor: color.surfaceHover,
          },
          "&:focus-visible": {
            outline: `2px solid ${color.borderFocus}`,
            outlineOffset: 1,
          },
        },
      },
    },
    MuiTooltip: {
      defaultProps: {
        arrow: false,
        enterDelay: 300,
      },
      styleOverrides: {
        tooltip: {
          backgroundColor: color.surfaceOverlay,
          color: color.textPrimary,
          border: `1px solid ${color.borderDefault}`,
          borderRadius: radius.xs,
          fontSize: typography.sizes.micro,
          padding: "4px 8px",
          boxShadow: shadow.subtle,
        },
      },
    },
    MuiDialog: {
      styleOverrides: {
        paper: {
          backgroundColor: color.surface,
          backgroundImage: "none",
          border: `1px solid ${color.borderDefault}`,
          borderRadius: radius.lg,
          boxShadow: shadow.overlay,
        },
      },
    },
    MuiDrawer: {
      styleOverrides: {
        paper: {
          backgroundColor: color.surface,
          backgroundImage: "none",
          borderRight: `1px solid ${color.borderSubtle}`,
        },
      },
    },
    MuiMenu: {
      styleOverrides: {
        paper: {
          backgroundColor: color.surfaceElevated,
          backgroundImage: "none",
          border: `1px solid ${color.borderDefault}`,
          borderRadius: radius.md,
          boxShadow: shadow.overlay,
          marginTop: 4,
        },
        list: {
          padding: 4,
        },
      },
    },
    MuiMenuItem: {
      styleOverrides: {
        root: {
          borderRadius: radius.xs,
          fontSize: typography.sizes.body,
          minHeight: 30,
          padding: "4px 10px",
          "&:hover": {
            backgroundColor: color.surfaceHover,
          },
          "&.Mui-selected": {
            backgroundColor: color.accentMuted,
            color: color.textPrimary,
            "&:hover": {
              backgroundColor: color.accentMuted,
            },
          },
        },
      },
    },
    MuiOutlinedInput: {
      styleOverrides: {
        root: {
          backgroundColor: color.canvas,
          borderRadius: radius.sm,
          fontSize: typography.sizes.body,
          "& .MuiOutlinedInput-notchedOutline": {
            borderColor: color.borderDefault,
          },
          "&:hover .MuiOutlinedInput-notchedOutline": {
            borderColor: color.borderStrong,
          },
          "&.Mui-focused .MuiOutlinedInput-notchedOutline": {
            borderColor: color.accent,
            borderWidth: 1,
          },
        },
        input: {
          padding: "6px 10px",
          height: "auto",
        },
      },
    },
    MuiSelect: {
      styleOverrides: {
        select: {
          padding: "5px 28px 5px 10px",
          fontSize: typography.sizes.meta,
        },
      },
    },
    MuiTabs: {
      styleOverrides: {
        root: {
          minHeight: 34,
          borderBottom: `1px solid ${color.borderSubtle}`,
        },
        indicator: {
          height: 2,
          backgroundColor: color.accent,
        },
      },
    },
    MuiTab: {
      styleOverrides: {
        root: {
          minHeight: 34,
          padding: "6px 12px",
          fontSize: typography.sizes.body,
          fontWeight: 500,
          color: color.textSecondary,
          "&.Mui-selected": {
            color: color.textPrimary,
          },
        },
      },
    },
    MuiTableCell: {
      styleOverrides: {
        root: {
          borderBottom: `1px solid ${color.borderSubtle}`,
          padding: "8px 12px",
          fontSize: typography.sizes.body,
        },
        head: {
          color: color.textMuted,
          fontSize: typography.sizes.micro,
          fontWeight: 600,
          textTransform: "uppercase",
          letterSpacing: "0.04em",
          backgroundColor: color.surface,
        },
      },
    },
    MuiTableRow: {
      styleOverrides: {
        root: {
          "&:hover": {
            backgroundColor: color.surfaceHover,
          },
        },
      },
    },
    MuiChip: {
      styleOverrides: {
        root: {
          borderRadius: radius.xs,
          height: 22,
          fontSize: typography.sizes.micro,
          fontWeight: 500,
        },
      },
    },
    MuiSkeleton: {
      styleOverrides: {
        root: {
          backgroundColor: color.surfaceElevated,
        },
      },
    },
    MuiDivider: {
      styleOverrides: {
        root: {
          borderColor: color.borderSubtle,
        },
      },
    },
  },
});
