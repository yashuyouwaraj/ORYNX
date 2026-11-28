<#
.SYNOPSIS
    OrynX PostgreSQL Consistent Backup Script (Step 37 — Hardened).
.DESCRIPTION
    Creates a unique timestamped custom-format pg_dump (.dump), SHA-256 checksum (.sha256),
    and JSON manifest (.manifest.json) without exposing credentials or allowing shell injection.
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$Container,
    [string]$Database = "orynx",
    [string]$User = "postgres",
    [string]$OutDir = ".\backups\postgres"
)

$ErrorActionPreference = "Stop"

$identRegex = '^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$'
foreach ($pair in @(
    @{ Name = "Container"; Val = $Container },
    @{ Name = "Database"; Val = $Database },
    @{ Name = "User"; Val = $User }
)) {
    if ($pair.Val -notmatch $identRegex) {
        throw "Invalid $($pair.Name) identifier: must match $identRegex"
    }
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$resolvedOutDir = (Resolve-Path -LiteralPath $OutDir).Path
if ($resolvedOutDir -match '[&|;<>`$"]') {
    throw "Output directory contains unsafe shell metacharacters: $resolvedOutDir"
}

$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddTHHmmssZ")
$rand = -join ((1..4) | ForEach-Object { '{0:x}' -f (Get-Random -Maximum 16) })
$baseName = "orynx-$Database-$ts-$PID-$rand"
$dumpFile = Join-Path $resolvedOutDir "$baseName.dump"
$shaFile = Join-Path $resolvedOutDir "$baseName.sha256"
$manifestFile = Join-Path $resolvedOutDir "$baseName.manifest.json"

if ((Test-Path -LiteralPath $dumpFile) -or (Test-Path -LiteralPath $shaFile) -or (Test-Path -LiteralPath $manifestFile)) {
    throw "Refusing to overwrite existing backup artifact: $dumpFile"
}

$sw = [System.Diagnostics.Stopwatch]::StartNew()
cmd /c "docker exec $Container pg_dump -U $User -d $Database -Fc --no-owner --no-privileges > `"$dumpFile`""
if ($LASTEXITCODE -ne 0) {
    if (Test-Path -LiteralPath $dumpFile) { Remove-Item -LiteralPath $dumpFile -Force }
    throw "pg_dump failed with exit code $LASTEXITCODE"
}
$sw.Stop()

$item = Get-Item -LiteralPath $dumpFile
if ($item.Length -le 0) {
    Remove-Item -LiteralPath $dumpFile -Force
    throw "Backup file is empty; aborting."
}

$hash = (Get-FileHash -LiteralPath $dumpFile -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -LiteralPath $shaFile -Value "$hash  $baseName.dump" -Encoding ASCII

$pgVer = (docker exec $Container psql -U $User -d $Database -tAc "SELECT version();" 2>$null | Select-Object -First 1)
if ([string]::IsNullOrWhiteSpace($pgVer)) { $pgVer = "unknown" }

$manifest = [ordered]@{
    platform        = "OrynX"
    database        = $Database
    timestampUtc    = $ts
    format          = "pg_dump_custom"
    dumpFile        = "$baseName.dump"
    sha256          = $hash
    sizeBytes       = $item.Length
    durationMs      = $sw.ElapsedMilliseconds
    postgresVersion = $pgVer.Trim()
} | ConvertTo-Json -Depth 3

Set-Content -LiteralPath $manifestFile -Value $manifest -Encoding UTF8
Write-Output "[OK] Backup created: $dumpFile ($($item.Length) bytes, $($sw.ElapsedMilliseconds)ms, sha256=$($hash.Substring(0,12))...)"
Write-Output "DUMP_FILE=$dumpFile"
