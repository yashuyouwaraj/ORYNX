<#
.SYNOPSIS
    OrynX PostgreSQL Backup Integrity Verifier (Step 37).
.DESCRIPTION
    Verifies SHA-256 checksum, manifest presence, and pg_restore --list archive TOC
    without touching any database.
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

$base = $DumpFile -replace '\.dump$', ''
$shaFile = "$base.sha256"
$manifestFile = "$base.manifest.json"

if (-not (Test-Path -LiteralPath $shaFile)) { throw "Missing checksum file: $shaFile" }
if (-not (Test-Path -LiteralPath $manifestFile)) { throw "Missing manifest file: $manifestFile" }

$expected = ((Get-Content -LiteralPath $shaFile -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
$actual = (Get-FileHash -LiteralPath $DumpFile -Algorithm SHA256).Hash.ToLowerInvariant()
if ($expected -ne $actual) {
    throw "SHA-256 checksum mismatch! expected=$expected actual=$actual"
}
Write-Output "[PASS] SHA-256 checksum verified"

$resolved = (Resolve-Path -LiteralPath $DumpFile).Path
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
