<#
.SYNOPSIS
    OrynX Environment Configuration Validator (Step 37 - Hardened).
.DESCRIPTION
    Validates .env (canonical environment config) without ever printing secret values or modifying the file.
    Detects duplicate keys and strips matching surrounding quotes before checking lengths/placeholders.
#>
param(
    [string]$File = ".env",
    [switch]$Template,
    [switch]$ObservabilityProfile,
    [switch]$Production
)

$ErrorActionPreference = "Stop"

if ($Production -and -not $PSBoundParameters.ContainsKey("File")) {
    Write-Output "[FAIL] Production validation requires an explicitly supplied environment file."
    Write-Output "[FIX] Pass the staging configuration with -File <path>."
    exit 2
}

if (-not (Test-Path -LiteralPath $File)) {
    Write-Output "[FAIL] Environment file not found: $File"
    Write-Output "[FIX] Supply an existing configuration file with -File <path>."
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

function Fail([string]$msg) {
    Write-Output "[FAIL] $msg"
    Write-Output "[FIX] Correct the named setting in the supplied file; see canonical .env and docs/runbooks/STAGING_DEPLOYMENT_CHECKLIST.md."
    $script:errors++
}
function Warn([string]$msg) { Write-Output "[WARN] $msg"; $script:warnings++ }
function Pass([string]$msg) { Write-Output "[PASS] $msg" }

function Test-ProductionHttpsUrl([string]$value, [string]$expectedPath) {
    if ([string]::IsNullOrWhiteSpace($value) -or $value.StartsWith("replace_with_")) { return $false }
    $uri = $null
    if (-not [Uri]::TryCreate($value.Trim(), [UriKind]::Absolute, [ref]$uri)) { return $false }
    $hostName = $uri.DnsSafeHost.ToLowerInvariant()
    if ($uri.Scheme -ne "https" -or $uri.IsLoopback -or
        -not [string]::IsNullOrEmpty($uri.UserInfo) -or
        -not [string]::IsNullOrEmpty($uri.Query) -or
        -not [string]::IsNullOrEmpty($uri.Fragment) -or
        $hostName -notmatch '^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$' -or
        $hostName -match '(^|\.)(localhost)$|^\d{1,3}(\.\d{1,3}){3}$') {
        return $false
    }
    if ($expectedPath -eq "<origin>") { return $uri.AbsolutePath -eq "/" }
    return $uri.AbsolutePath -eq $expectedPath
}

function Test-Pkcs8RsaPrivateKey([string]$pem) {
    if ([string]::IsNullOrWhiteSpace($pem)) { return $false }
    $normalized = $pem.Replace('\n', "`n")
    if ($normalized -notmatch "-----BEGIN PRIVATE KEY-----" -or
        $normalized -notmatch "-----END PRIVATE KEY-----") {
        return $false
    }
    $base64 = $normalized.Replace("-----BEGIN PRIVATE KEY-----", "").Replace("-----END PRIVATE KEY-----", "") -replace "\s", ""
    $key = $null
    try {
        $der = [Convert]::FromBase64String($base64)
        $key = [System.Security.Cryptography.CngKey]::Import(
            $der, [System.Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob)
        return $key.Algorithm.Algorithm -eq "RSA" -and $key.KeySize -ge 2048
    } catch [FormatException] {
        return $false
    } catch [System.Security.Cryptography.CryptographicException] {
        return $false
    } catch [System.Management.Automation.MethodInvocationException] {
        return $false
    } finally {
        if ($null -ne $key) { $key.Dispose() }
    }
}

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

if ($Production) {
    foreach ($key in $vars.Keys) {
        if ($vars[$key].StartsWith("replace_with_")) {
            Fail "Placeholder value still set for $key"
        }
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

if ($Production) {
    $activeKeyId = if ($vars.ContainsKey("ORYNX_AUTH_JWT_ACTIVE_KEY_ID")) { $vars["ORYNX_AUTH_JWT_ACTIVE_KEY_ID"].Trim() } else { "" }
    if ([string]::IsNullOrWhiteSpace($activeKeyId) -or $activeKeyId.StartsWith("replace_with_")) {
        Fail "Production requires a stable ORYNX_AUTH_JWT_ACTIVE_KEY_ID"
    } else {
        Pass "Persistent JWT key ID is configured"
    }

    if ($ephemeralDev -ne "false") {
        Fail "Production requires ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false"
    } else {
        Pass "Ephemeral JWT signing is disabled"
    }
    if (-not [string]::IsNullOrWhiteSpace($privPem)) {
        if (-not (Test-Pkcs8RsaPrivateKey $privPem)) {
            Fail "Production RS256 signing key must be a valid PKCS#8 RSA private key of at least 2048 bits"
        } else {
            Pass "Persistent RS256 signing key is configured"
        }
    } elseif (-not [string]::IsNullOrWhiteSpace($privPath)) {
        $keyText = $null
        $keyStream = $null
        try {
            $keyStream = [System.IO.File]::OpenRead($privPath)
            $keyStream.Dispose()
            $keyStream = $null
            $keyText = [System.IO.File]::ReadAllText($privPath)
        } catch [System.IO.IOException] {
            $keyText = $null
        } catch [System.UnauthorizedAccessException] {
            $keyText = $null
        } catch [System.ArgumentException] {
            $keyText = $null
        } finally {
            if ($null -ne $keyStream) { $keyStream.Dispose() }
        }
        if ($null -eq $keyText) {
            Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PATH must identify a readable key file"
        } elseif (-not (Test-Pkcs8RsaPrivateKey $keyText)) {
            Fail "Production RS256 signing key file must contain a valid PKCS#8 RSA private key of at least 2048 bits"
        } else {
            Pass "Persistent RS256 signing key file is configured"
        }
    } else {
        Fail "Production requires ORYNX_AUTH_JWT_PRIVATE_KEY_PEM or ORYNX_AUTH_JWT_PRIVATE_KEY_PATH"
    }
} elseif ((-not $Template) -and [string]::IsNullOrWhiteSpace($privPem) -and [string]::IsNullOrWhiteSpace($privPath)) {
    if ($ephemeralDev -eq "true") {
        Warn "ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true - acceptable for local dev only, never in production"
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
    Warn "Legacy HS256 migration mode is enabled - ensure a sunset plan is active"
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

$bootEnabled = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_ENABLED")) { $vars["ORYNX_AUTH_BOOTSTRAP_ENABLED"].Trim().ToLowerInvariant() } else { "false" }
$svcAuth = if ($vars.ContainsKey("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN")) { $vars["ORYNX_INTERNAL_SERVICE_AUTH_TOKEN"].Trim() } else { "" }
if ((-not [string]::IsNullOrEmpty($svcAuth)) -or $Production) {
    $svcBytes = [System.Text.Encoding]::UTF8.GetByteCount($svcAuth)
    if ([string]::IsNullOrEmpty($svcAuth) -and $Production) {
        Fail "Production requires ORYNX_INTERNAL_SERVICE_AUTH_TOKEN"
    } elseif ($Production -and $svcAuth.StartsWith("replace_with_")) {
        Fail "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must be replaced with a secret-manager value"
    } elseif ($svcBytes -lt 32) {
        Fail "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must be at least 32 UTF-8 bytes when configured (current: $svcBytes bytes)"
    } else {
        Pass "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN satisfies >= 32-byte minimum length"
    }

}

if ($Production) {
    $masterKey = if ($vars.ContainsKey("ORYNX_SECRETS_MASTER_KEY")) { $vars["ORYNX_SECRETS_MASTER_KEY"].Trim() } else { "" }
    $masterKeyValid = $false
    if ([string]::IsNullOrWhiteSpace($masterKey) -or $masterKey.StartsWith("replace_with_")) {
        Fail "Production requires ORYNX_SECRETS_MASTER_KEY"
    } else {
        try { $masterKeyValid = [Convert]::FromBase64String($masterKey).Length -eq 32 } catch [FormatException] {}
        if (-not $masterKeyValid) {
            $masterKeyValid = [System.Text.Encoding]::UTF8.GetByteCount($masterKey) -eq 32
        }
        if (-not $masterKeyValid) {
            Fail "ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes"
        } else {
            Pass "ORYNX_SECRETS_MASTER_KEY has valid 256-bit key material"
        }
    }

    $oauthState = if ($vars.ContainsKey("ORYNX_CONNECTORS_OAUTH_STATE_SECRET")) { $vars["ORYNX_CONNECTORS_OAUTH_STATE_SECRET"].Trim() } else { "" }
    if ([string]::IsNullOrWhiteSpace($oauthState) -or $oauthState.StartsWith("replace_with_")) {
        Fail "Production requires ORYNX_CONNECTORS_OAUTH_STATE_SECRET from the secret manager"
    } elseif ([System.Text.Encoding]::UTF8.GetByteCount($oauthState) -lt 32) {
        Fail "ORYNX_CONNECTORS_OAUTH_STATE_SECRET must contain at least 32 UTF-8 bytes"
    } else {
        Pass "ORYNX_CONNECTORS_OAUTH_STATE_SECRET is configured with sufficient length"
    }

    foreach ($key in @("ORYNX_CORS_ALLOWED_ORIGINS", "WEBSOCKET_ALLOWED_ORIGINS")) {
        $value = if ($vars.ContainsKey($key)) { $vars[$key].Trim() } else { "" }
        $origins = @($value.Split(",") | ForEach-Object { $_.Trim() })
        if ([string]::IsNullOrWhiteSpace($value) -or $origins.Count -eq 0 -or
            ($origins | Where-Object { [string]::IsNullOrWhiteSpace($_) -or -not (Test-ProductionHttpsUrl $_ "<origin>") })) {
            Fail "$key must contain only explicit HTTPS origins with public DNS hosts"
        } else {
            Pass "$key contains explicit HTTPS origins"
        }
    }

    foreach ($key in @("NEXT_PUBLIC_API_BASE_URL", "NEXT_PUBLIC_WS_BASE_URL")) {
        $value = if ($vars.ContainsKey($key)) { $vars[$key].Trim() } else { "" }
        if (-not (Test-ProductionHttpsUrl $value "<origin>")) {
            Fail "$key must be an explicit HTTPS URL with a public DNS host"
        } else {
            Pass "$key is configured with HTTPS"
        }
    }

    foreach ($key in @("ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED", "ORYNX_JWT_LEGACY_HS256_ENABLED")) {
        if ($vars.ContainsKey($key) -and $vars[$key].Trim().ToLowerInvariant() -eq "true") {
            Fail "Legacy HS256 JWT mode is forbidden in production"
        }
    }

    $googleCallback = if ($vars.ContainsKey("ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI")) { $vars["ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI"].Trim() } else { "" }
    if (-not (Test-ProductionHttpsUrl $googleCallback "/api/v1/connectors/oauth/google/callback")) {
        Fail "Production Google OAuth callback must be HTTPS and use the supported callback path"
    } else {
        Pass "Production Google OAuth callback is configured"
    }

    $frontendRedirect = if ($vars.ContainsKey("ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL")) { $vars["ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL"].Trim() } else { "" }
    if (-not (Test-ProductionHttpsUrl $frontendRedirect "/integrations")) {
        Fail "Production OAuth frontend redirect must be HTTPS and use /integrations"
    } else {
        Pass "Production OAuth frontend redirect is configured"
    }

    foreach ($key in @("GOOGLE_OAUTH_CLIENT_ID", "GOOGLE_OAUTH_CLIENT_SECRET")) {
        $value = if ($vars.ContainsKey($key)) { $vars[$key].Trim() } else { "" }
        if ([string]::IsNullOrWhiteSpace($value) -or $value.StartsWith("replace_with_")) {
            Fail "Production requires $key"
        }
    }

    if (-not $vars.ContainsKey("ORYNX_SECURITY_HSTS_ENABLED") -or $vars["ORYNX_SECURITY_HSTS_ENABLED"].Trim().ToLowerInvariant() -ne "true") {
        Fail "Production requires ORYNX_SECURITY_HSTS_ENABLED=true"
    } else {
        Pass "Production HSTS is enabled"
    }

    if (-not $vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_ENABLED") -or $bootEnabled -ne "false") {
        Fail "Production requires ORYNX_AUTH_BOOTSTRAP_ENABLED=false"
    } else {
        Pass "Admin bootstrap is disabled"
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
if (-not $Production -and $bootEnabled -eq "true") {
    Warn "ORYNX_AUTH_BOOTSTRAP_ENABLED=true - disable after initial ADMIN provisioning"
    $bootEmail = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_EMAIL")) { $vars["ORYNX_AUTH_BOOTSTRAP_EMAIL"].Trim() } else { "" }
    $bootPass = if ($vars.ContainsKey("ORYNX_AUTH_BOOTSTRAP_PASSWORD")) { $vars["ORYNX_AUTH_BOOTSTRAP_PASSWORD"] } else { "" }
    if ([string]::IsNullOrWhiteSpace($bootEmail) -or ($bootEmail -notmatch "^[^@\s]+@[^@\s]+\.[^@\s]+$")) {
        Fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires a valid ORYNX_AUTH_BOOTSTRAP_EMAIL"
    }
    if ([string]::IsNullOrEmpty($bootPass) -or $bootPass.Length -lt 12) {
        Fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires ORYNX_AUTH_BOOTSTRAP_PASSWORD >= 12 characters"
    }
} elseif (-not $Production) {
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
