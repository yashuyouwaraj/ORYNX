<#
.SYNOPSIS
  Safe explicit environment selector and validator for ORYNX.
.DESCRIPTION
  Canonical inventory lives in root `.env`. Isolated per-environment secrets
  live outside the repository under `%USERPROFILE%\.orynx\secrets\<env>.secrets.env`.
  Blocks ambiguous or production targets (unless explicitly approved), blocks
  localhost/127.0.0.1/docker-desktop values in staging/production, and never
  prints secret values.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("local", "docker-desktop", "staging", "production")]
    [string]$Environment,

    [switch]$AllowProduction,
    [switch]$Validate,
    [switch]$ShowSecretPath
)

$ErrorActionPreference = "Stop"

if ($Environment -eq "production" -and -not $AllowProduction) {
    throw "Production environment selection rejected. Pass -AllowProduction only with explicit operator approval."
}

$secretDir = Join-Path $env:USERPROFILE ".orynx\secrets"
$secretFile = Join-Path $secretDir "$Environment.secrets.env"

if (-not (Test-Path -LiteralPath $secretFile -PathType Leaf)) {
    throw "Isolated secret file for '$Environment' not found: $secretFile"
}

if ($Environment -in @("staging", "production")) {
    $badHits = Select-String -LiteralPath $secretFile -Pattern 'localhost|127\.0\.0\.1|docker-desktop' |
        Where-Object { $_.Line -notmatch '^\s*#' }
    if ($badHits) {
        throw "Local setting (localhost/127.0.0.1/docker-desktop) detected in '$Environment' configuration. Refusing to load."
    }
}

Write-Output "ENV_SELECTED: $Environment -> isolated store ($Environment.secrets.env)"
if ($ShowSecretPath) {
    Write-Output "SECRET_FILE: $secretFile"
}

if ($Validate) {
    $validator = Join-Path $PSScriptRoot "validate-env.ps1"
    $vArgs = @("-File", $secretFile)
    if ($Environment -in @("staging", "production")) {
        $vArgs += "-Production"
    }
    & powershell.exe -NoProfile @($validator) @vArgs
    exit $LASTEXITCODE
}
