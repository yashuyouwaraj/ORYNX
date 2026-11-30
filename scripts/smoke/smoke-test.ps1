<#
.SYNOPSIS
    OrynX Live Multi-Container Smoke Test Framework (Step 37 — Hardened).
.DESCRIPTION
    Validates a running OrynX Compose stack through Gateway: health, registration,
    login, profile, workflow create/list, and logout revocation. Non-destructive.
    Requires explicit -GatewayUrl and refuses localhost targets unless -AllowLocalhost is passed.
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$GatewayUrl,
    [int]$TimeoutSeconds = 60,
    [switch]$AllowLocalhost
)

$ErrorActionPreference = "Stop"

$uri = [System.Uri]$GatewayUrl
if (($uri.Host -in @("localhost", "127.0.0.1", "::1")) -and (-not $AllowLocalhost)) {
    throw "[REFUSED] Smoke test targeting localhost ($GatewayUrl) requires -AllowLocalhost to prevent accidentally mutating a developer's live local stack."
}

$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddHHmmss")
$smokeEmail = "smoke-$ts@orynx.local"
$smokePass = "OrynX-Smoke-Passphrase-$ts!"

Write-Output "=== OrynX Smoke Test (target=$GatewayUrl, timeout=${TimeoutSeconds}s) ==="

$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$ready = $false
while ((Get-Date) -lt $deadline) {
    try {
        $resp = Invoke-WebRequest -Uri "$GatewayUrl/actuator/health/readiness" -UseBasicParsing -TimeoutSec 5
        if ($resp.StatusCode -eq 200) { $ready = $true; break }
    } catch {}
    Start-Sleep -Seconds 2
}
if (-not $ready) { throw "Gateway readiness probe timed out after ${TimeoutSeconds}s" }
Write-Output "[PASS] Gateway readiness probe UP"

Invoke-WebRequest -Uri "$GatewayUrl/api/v1/auth/health" -UseBasicParsing -TimeoutSec 5 | Out-Null
Write-Output "[PASS] Auth service health reachable via Gateway"

$regPayload = @{ email = $smokeEmail; password = $smokePass } | ConvertTo-Json
$regResp = Invoke-WebRequest -Uri "$GatewayUrl/api/v1/users/register" -Method Post -ContentType "application/json" -Body $regPayload -UseBasicParsing
if ($regResp.Content -match '\$2a\$') { throw "Registration response leaked password hash!" }
Write-Output "[PASS] User registration succeeded without password hash leakage"

$loginResp = Invoke-RestMethod -Uri "$GatewayUrl/api/v1/users/login" -Method Post -ContentType "application/json" -Body $regPayload
$token = $loginResp.data
if ([string]::IsNullOrWhiteSpace($token)) { throw "Failed to extract JWT from login response" }
Write-Output "[PASS] Login issued JWT"

$headers = @{ Authorization = "Bearer $token" }
Invoke-RestMethod -Uri "$GatewayUrl/api/v1/users/profile" -Headers $headers | Out-Null
Write-Output "[PASS] Authenticated /api/v1/users/profile succeeded"

$wfPayload = @{
    name  = "smoke-wf-$ts"
    goal  = "Step 37 smoke test"
    tasks = @(
        @{ taskKey = "smoke-step"; name = "Smoke Step" }
    )
} | ConvertTo-Json -Depth 4
Invoke-RestMethod -Uri "$GatewayUrl/api/v1/workflows" -Method Post -Headers $headers -ContentType "application/json" -Body $wfPayload | Out-Null
Invoke-RestMethod -Uri "$GatewayUrl/api/v1/workflows" -Headers $headers | Out-Null
Write-Output "[PASS] Workflow create and list succeeded via Gateway -> Orchestrator"

Invoke-RestMethod -Uri "$GatewayUrl/api/v1/users/logout" -Method Post -Headers $headers | Out-Null
$revokedRejected = $false
try {
    Invoke-WebRequest -Uri "$GatewayUrl/api/v1/users/profile" -Headers $headers -UseBasicParsing | Out-Null
} catch {
    if ($_.Exception.Response -and $_.Exception.Response.StatusCode.value__ -eq 401) {
        $revokedRejected = $true
    }
}
if (-not $revokedRejected) { throw "Expected 401 after logout on /api/v1/users/profile" }
Write-Output "[PASS] Logout revoked JWT (subsequent /profile returned 401)"
Write-Output "=== OrynX Smoke Test PASSED ==="
