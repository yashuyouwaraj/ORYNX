<#
.SYNOPSIS
    OrynX Environment Configuration Validator (Step 37 — Hardened).
.DESCRIPTION
    Validates .env or .env.example without ever printing secret values or modifying the file.
    Detects duplicate keys and strips matching surrounding quotes before checking lengths/placeholders.
#>
param(
    [string]$File = ".env",
    [switch]$Template,
    [switch]$ObservabilityProfile,
    [switch]$Production
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $File)) {
    Write-Error "[ERROR] Environment file not found: $File"
    exit 1
}

function Strip-MatchingQuotes([string]$s) {
    if ($s.Length -ge 2) {
        if (($s.StartsWith('"') -and $s.EndsWith('"')) -or ($s.StartsWith("'") -and $s.EndsWith("'"))) {
            return $s.Substring(1, $s.Length - 2)
        }
    }
    return $s
}

$vars = @{}
$errors = 0
$warnings = 0

function Fail([string]$msg) { Write-Output "[FAIL] $msg"; $script:errors++ }
function Warn([string]$msg) { Write-Output "[WARN] $msg"; $script:warnings++ }
function Pass([string]$msg) { Write-Output "[PASS] $msg" }

foreach ($rawLine in Get-Content -LiteralPath $File) {
    $line = $rawLine.TrimEnd("`r")
    if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith("#")) { continue }
    $idx = $line.IndexOf("=")
    if ($idx -gt 0) {
        $k = $line.Substring(0, $idx).Trim()
        $v = Strip-MatchingQuotes ($line.Substring($idx + 1).Trim())
        if ($vars.ContainsKey($k)) {
            Warn "Duplicate key detected in ${File}: $k (last value wins)"
        }
        $vars[$k] = $v
    }
}

$required = @(
    "POSTGRES_DB",
    "POSTGRES_USER",
    "POSTGRES_PASSWORD",
    "SPRING_DATASOURCE_USERNAME",
    "SPRING_DATASOURCE_PASSWORD",
    "NVIDIA_API_KEY"
)

foreach ($k in $required) {
    $val = if ($vars.ContainsKey($k)) { $vars[$k] } else { "" }
    if ([string]::IsNullOrWhiteSpace($val)) {
        Fail "Missing required variable: $k"
    } elseif ((-not $Template) -and $val.StartsWith("replace_with_")) {
        Fail "Placeholder value still set for $k (must be replaced before runtime)"
    } else {
        Pass "Required variable present: $k"
    }
}

$privPem = if ($vars.ContainsKey("ORYNX_AUTH_JWT_PRIVATE_KEY_PEM")) { $vars["ORYNX_AUTH_JWT_PRIVATE_KEY_PEM"] } else { "" }
$privPath = if ($vars.ContainsKey("ORYNX_AUTH_JWT_PRIVATE_KEY_PATH")) { $vars["ORYNX_AUTH_JWT_PRIVATE_KEY_PATH"] } else { "" }
$ephemeralDev = if ($vars.ContainsKey("ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED")) { $vars["ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED"].Trim().ToLowerInvariant() } else { "false" }

if ((-not $Template) -and [string]::IsNullOrWhiteSpace($privPem) -and [string]::IsNullOrWhiteSpace($privPath)) {
    if ($ephemeralDev -eq "true") {
        if ($Production) { Fail "ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true is forbidden in production" }
        else { Warn "ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true — acceptable for local dev only, never in production" }
    } else {
        Fail "RS256 signing requires ORYNX_AUTH_JWT_PRIVATE_KEY_PEM or ORYNX_AUTH_JWT_PRIVATE_KEY_PATH"
    }
} else {
    Pass "RS256 signing key configuration present or template mode"
}

$jwksUri = if ($vars.ContainsKey("ORYNX_JWT_JWKS_URI")) { $vars["ORYNX_JWT_JWKS_URI"].Trim() } else { "" }
if (-not [string]::IsNullOrWhiteSpace($jwksUri)) {
    if ($jwksUri -notmatch "^https?://[^@/\s]+") {
        Fail "ORYNX_JWT_JWKS_URI must be an http(s) URL without embedded credentials"
    } else {
        Pass "ORYNX_JWT_JWKS_URI format valid"
    }
}

$legacyAuth = if ($vars.ContainsKey("ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED")) { $vars["ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
$legacyVerify = if ($vars.ContainsKey("ORYNX_JWT_LEGACY_HS256_ENABLED")) { $vars["ORYNX_JWT_LEGACY_HS256_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
$jwt = if ($vars.ContainsKey("JWT_SECRET")) { $vars["JWT_SECRET"] } else { "" }
if ($legacyAuth -eq "true" -or $legacyVerify -eq "true") {
    Warn "Legacy HS256 migration mode is enabled — ensure a sunset plan is active"
    $jwtBytes = [System.Text.Encoding]::UTF8.GetByteCount($jwt)
    if ($jwtBytes -lt 32) {
        Fail "JWT_SECRET must be at least 32 UTF-8 bytes when legacy HS256 is enabled (current: $jwtBytes bytes)"
    }
} elseif (-not [string]::IsNullOrEmpty($jwt)) {
    $jwtBytes = [System.Text.Encoding]::UTF8.GetByteCount($jwt)
    if ($jwtBytes -lt 32) {
        Fail "JWT_SECRET must be at least 32 UTF-8 bytes if provided (current: $jwtBytes bytes)"
    } else {
        Pass "Optional JWT_SECRET satisfies >= 32-byte minimum length"
    }
}

$svcAuth = if ($vars.ContainsKey("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN")) { $vars["ORYNX_INTERNAL_SERVICE_AUTH_TOKEN"].Trim() } else { "" }
if (-not [string]::IsNullOrEmpty($svcAuth)) {
    $svcBytes = [System.Text.Encoding]::UTF8.GetByteCount($svcAuth)
    if ($svcBytes -lt 32) {
        Fail "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must be at least 32 UTF-8 bytes when configured (current: $svcBytes bytes)"
    } else {
        Pass "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN satisfies >= 32-byte minimum length"
    }

    if ($Production) {
        $masterKey = if ($vars.ContainsKey("ORYNX_SECRETS_MASTER_KEY")) { $vars["ORYNX_SECRETS_MASTER_KEY"].Trim() } else { "" }
        if ([string]::IsNullOrWhiteSpace($masterKey) -or $masterKey.StartsWith("replace_with_")) {
            Fail "Production requires ORYNX_SECRETS_MASTER_KEY"
        } else {
            Pass "Production secrets master key is configured"
        }

        $oauthState = if ($vars.ContainsKey("ORYNX_CONNECTORS_OAUTH_STATE_SECRET")) { $vars["ORYNX_CONNECTORS_OAUTH_STATE_SECRET"].Trim() } else { "" }
        if ([string]::IsNullOrWhiteSpace($oauthState) -or $oauthState.StartsWith("replace_with_")) {
            Fail "Production requires ORYNX_CONNECTORS_OAUTH_STATE_SECRET"
        } else {
            Pass "Production OAuth state secret is configured"
        }

        $legacyAuth = if ($vars.ContainsKey("ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED")) { $vars["ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
        $legacyVerify = if ($vars.ContainsKey("ORYNX_JWT_LEGACY_HS256_ENABLED")) { $vars["ORYNX_JWT_LEGACY_HS256_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
        if ($legacyAuth -eq "true" -or $legacyVerify -eq "true") {
            Fail "Legacy HS256 JWT mode is forbidden in production"
        } else {
            Pass "Legacy HS256 JWT mode is disabled"
        }

        $corsCsv = if ($vars.ContainsKey("ORYNX_CORS_ALLOWED_ORIGINS")) { $vars["ORYNX_CORS_ALLOWED_ORIGINS"].Trim() } else { "http://localhost:3000,http://127.0.0.1:3000" }
        $corsOrigins = $corsCsv.Split(",") | ForEach-Object { $_.Trim() } | Where-Object { $_ }
        if ($corsOrigins.Count -eq 0 -or $corsOrigins -contains "*") {
            Fail "Production CORS origins must be explicit and cannot contain '*'"
        } elseif ($corsOrigins | Where-Object { $_ -match '^https?://(localhost|127\.0\.0\.1)([:/]|$)' }) {
            Fail "Production CORS origins cannot use localhost or loopback"
        } else {
            Pass "Production CORS origins are explicit"
        }

        $callback = if ($vars.ContainsKey("ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI")) { $vars["ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI"].Trim() } else { "" }
        if ([string]::IsNullOrWhiteSpace($callback) -or $callback -notmatch '^https://[^@/\s]+/' -or $callback.StartsWith("replace_with_")) {
            Fail "Production Google OAuth callback must use an approved HTTPS URL"
        } else {
            Pass "Production Google OAuth callback is configured"
        }

        if ($bootEnabled -eq "true") {
            Fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true is forbidden in production"
        }
    }
}

if ($vars.ContainsKey("POSTGRES_PASSWORD") -and $vars.ContainsKey("SPRING_DATASOURCE_PASSWORD")) {
    if ($vars["POSTGRES_PASSWORD"] -ne $vars["SPRING_DATASOURCE_PASSWORD"]) {
        Warn "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD differ (verify intentional separate DB roles)"
    } else {
        Pass "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD are consistent"
    }
}

$bootEnabled = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_ENABLED")) { $vars["ORYNX_AUTH_BOOTSTRAP_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
if ($bootEnabled -eq "true") {
    Warn "ORYNX_AUTH_BOOTSTRAP_ENABLED=true — disable after initial ADMIN provisioning"
    $bootEmail = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_EMAIL")) { $vars["ORYNX_AUTH_BOOTSTRAP_EMAIL"].Trim() } else { "" }
    $bootPass = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_PASSWORD")) { $vars["ORYNX_AUTH_BOOTSTRAP_PASSWORD"] } else { "" }
    if ([string]::IsNullOrWhiteSpace($bootEmail) -or ($bootEmail -notmatch "^[^@\s]+@[^@\s]+\.[^@\s]+$")) {
        Fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires a valid ORYNX_AUTH_BOOTSTRAP_EMAIL"
    }
    if ([string]::IsNullOrEmpty($bootPass) -or $bootPass.Length -lt 12) {
        Fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires ORYNX_AUTH_BOOTSTRAP_PASSWORD >= 12 characters"
    }
} else {
    Pass "ORYNX_AUTH_BOOTSTRAP_ENABLED is safely disabled"
}

if ($ObservabilityProfile) {
    foreach ($k in @("GRAFANA_ADMIN_PASSWORD", "POSTGRES_MONITOR_PASSWORD")) {
        $val = if ($vars.ContainsKey($k)) { $vars[$k] } else { "" }
        if ([string]::IsNullOrWhiteSpace($val)) {
            Fail "Observability profile requires $k"
        } elseif ((-not $Template) -and $val.StartsWith("replace_with_")) {
            Fail "Placeholder value still set for observability variable $k"
        } else {
            Pass "Observability variable present: $k"
        }
    }
}

Write-Output "=== Validation Summary ($File): errors=$errors warnings=$warnings ==="
if ($errors -gt 0) { exit 1 }
exit 0
