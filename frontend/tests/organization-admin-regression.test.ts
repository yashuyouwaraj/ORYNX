import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";

const root = process.cwd();

test("organization/page.tsx removes legacy react-router-dom GitHub views", () => {
  const src = readFileSync(join(root, "src/app/organization/page.tsx"), "utf8");
  assert.ok(src.includes("OrganizationView"), "OrganizationView must be rendered");
  assert.ok(!src.includes("GitHubConnectionsView"), "Legacy GitHubConnectionsView must not be imported");
  assert.ok(!src.includes("GitHubTriggerConfigView"), "Legacy GitHubTriggerConfigView must not be imported");
  assert.ok(!src.includes("GitHubDeliveryHistoryView"), "Legacy GitHubDeliveryHistoryView must not be imported");
  assert.ok(!src.includes("react-router-dom"), "Must not use react-router-dom in Next.js App Router");
});

test("navigation.ts, AppShell.tsx, and CommandPalette.tsx gate organization, permissions, and admin behind ADMIN role", () => {
  const navSrc = readFileSync(join(root, "src/components/shell/navigation.ts"), "utf8");
  const shellSrc = readFileSync(join(root, "src/components/shell/AppShell.tsx"), "utf8");
  const paletteSrc = readFileSync(join(root, "src/components/command/CommandPalette.tsx"), "utf8");

  for (const href of ["/organization", "/permissions", "/admin"]) {
    const idx = navSrc.indexOf(`href: "${href}"`);
    assert.ok(idx !== -1, `Route ${href} must be registered`);
    const block = navSrc.slice(idx, idx + 220);
    assert.ok(block.includes("adminOnly: true"), `${href} must be flagged adminOnly: true`);
  }

  assert.ok(shellSrc.includes('const isAdmin = authProfile?.role?.toUpperCase() === "ADMIN"'), "AppShell must compute isAdmin from JWT role");
  assert.ok(shellSrc.includes("if (visibleItems.length === 0)"), "AppShell must omit empty admin sections for regular users");
  assert.ok(shellSrc.includes('keyLower === "t" && isAdmin'), "AppShell must gate G T shortcut behind isAdmin");
  assert.ok(shellSrc.includes('keyLower === "p" && isAdmin'), "AppShell must gate G P shortcut behind isAdmin");
  assert.ok(shellSrc.includes('keyLower === "x" && isAdmin'), "AppShell must gate G X shortcut behind isAdmin");

  assert.ok(paletteSrc.includes('role?.toUpperCase() === "ADMIN"'), "CommandPalette must gate admin routes behind ADMIN role");
  assert.ok(paletteSrc.includes("nav-organization") && paletteSrc.includes("nav-permissions") && paletteSrc.includes("nav-admin"), "CommandPalette must register gated admin items");
});

test("OrganizationView and PermissionsView enforce Administrator Access Required (403) gate", () => {
  const orgSrc = readFileSync(join(root, "src/components/organization/OrganizationView.tsx"), "utf8");
  const permSrc = readFileSync(join(root, "src/components/permissions/PermissionsView.tsx"), "utf8");

  assert.ok(orgSrc.includes("Administrator Access Required (403)"), "OrganizationView must render 403 gate for non-admins");
  assert.ok(permSrc.includes("Administrator Access Required (403)"), "PermissionsView must render 403 gate for non-admins");
});

test("Landing, Auth, Integrations, PageHeader, and Admin views integrate React Bits components", () => {
  const landingSrc = readFileSync(join(root, "src/components/landing/PublicLandingView.tsx"), "utf8");
  const adminSrc = readFileSync(join(root, "src/components/admin/AdminConsoleView.tsx"), "utf8");
  const authSrc = readFileSync(join(root, "src/components/auth/AuthFormView.tsx"), "utf8");
  const intSrc = readFileSync(join(root, "src/components/integrations/IntegrationsView.tsx"), "utf8");
  const headerSrc = readFileSync(join(root, "src/components/ui/PageHeader.tsx"), "utf8");

  for (const name of ["LandingHoloMosaicBackground", "BlurText", "BorderGlow", "CardSwap", "ChromaGrid", "CountUp", "DecryptedText", "FlowingMenu", "GlareHover", "GlassIcons", "GradientText", "LogoLoop", "MagicBento", "Magnet", "ReflectiveCard", "RotatingText", "SpotlightCard", "StarBorder", "Stepper"]) {
    assert.ok(landingSrc.includes(name), `PublicLandingView must integrate ${name}`);
  }
  for (const name of ["PillNav", "CountUp", "SpotlightCard", "AnimatedList"]) {
    assert.ok(adminSrc.includes(name), `AdminConsoleView must integrate ${name}`);
  }
  for (const name of ["Aurora", "AnimatedContent", "BlurText", "SpotlightCard", "StarBorder"]) {
    assert.ok(authSrc.includes(name), `AuthFormView must integrate ${name}`);
  }
  assert.ok(intSrc.includes("getGoogleOAuthStatus"), "IntegrationsView must wire getGoogleOAuthStatus");
  assert.ok(intSrc.includes("SpotlightCard") && intSrc.includes("GlassIcons"), "IntegrationsView must integrate SpotlightCard and GlassIcons");
  assert.ok(headerSrc.includes("FadeContent"), "PageHeader must integrate FadeContent");
});
