<#
.SYNOPSIS
    OrynX PostgreSQL Backup Integrity Verifier (Step 37 — Hardened).
.DESCRIPTION
    Verifies SHA-256 checksum, manifest JSON consistency (sha256 + sizeBytes),
    and pg_restore --list archive TOC without touching any database.
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$DumpFile,
    [string]$Container = ""
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $DumpFile)) {
    throw "Dump file not found: $DumpFile"
}
if (-not [string]::IsNullOrWhiteSpace($Container) -and ($Container -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$')) {
    throw "Invalid Container identifier"
}

$resolved = (Resolve-Path -LiteralPath $DumpFile).Path
if ($resolved -match '[&|;<>`$"]') {
    throw "Dump file path contains unsafe shell metacharacters"
}

$base = $resolved -replace '\.dump$', ''
$shaFile = "$base.sha256"
$manifestFile = "$base.manifest.json"

if (-not (Test-Path -LiteralPath $shaFile)) { throw "Missing checksum file: $shaFile" }
if (-not (Test-Path -LiteralPath $manifestFile)) { throw "Missing manifest file: $manifestFile" }

$expected = ((Get-Content -LiteralPath $shaFile -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
$actual = (Get-FileHash -LiteralPath $resolved -Algorithm SHA256).Hash.ToLowerInvariant()
if ($expected -ne $actual) {
    throw "SHA-256 checksum mismatch! expected=$expected actual=$actual"
}

$manifest = Get-Content -LiteralPath $manifestFile -Raw | ConvertFrom-Json
$actualSize = (Get-Item -LiteralPath $resolved).Length
if ($manifest.sha256.ToLowerInvariant() -ne $actual) {
    throw "Manifest sha256 mismatch! manifest=$($manifest.sha256) actual=$actual"
}
if ([long]$manifest.sizeBytes -ne $actualSize) {
    throw "Manifest sizeBytes mismatch! manifest=$($manifest.sizeBytes) actual=$actualSize"
}
Write-Output "[PASS] SHA-256 checksum and manifest consistency verified"

if (-not [string]::IsNullOrWhiteSpace($Container)) {
    $tocLines = cmd /c "docker exec -i $Container pg_restore --list < `"$resolved`""
} else {
    $tocLines = cmd /c "docker run --rm -i postgres:17 pg_restore --list < `"$resolved`""
}
if ($LASTEXITCODE -ne 0) {
    throw "pg_restore --list failed with exit code $LASTEXITCODE"
}

$entries = ($tocLines | Where-Object { $_ -and (-not $_.StartsWith(";")) }).Count
if ($entries -le 0) {
    throw "pg_restore --list found no archive entries"
}
Write-Output "[PASS] pg_restore TOC verified ($entries archive entries)"
