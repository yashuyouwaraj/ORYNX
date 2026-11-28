<#
.SYNOPSIS
    OrynX PostgreSQL Safe Restore Script (Step 37 — Hardened).
.DESCRIPTION
    Refuses destructive restoration by default. Enforces strict identifier validation,
    case-insensitive primary/prod database protection, and mandatory pre-restore checksum
    and manifest verification.
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$Container,
    [Parameter(Mandatory = $true)]
    [string]$DumpFile,
    [Parameter(Mandatory = $true)]
    [string]$TargetDatabase,
    [string]$User = "postgres",
    [switch]$ConfirmDestructive,
    [switch]$AllowPrimaryDb
)

$ErrorActionPreference = "Stop"

$identRegex = '^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$'
foreach ($pair in @(
    @{ Name = "Container"; Val = $Container },
    @{ Name = "TargetDatabase"; Val = $TargetDatabase },
    @{ Name = "User"; Val = $User }
)) {
    if ($pair.Val -notmatch $identRegex) {
        throw "[REFUSED] Invalid $($pair.Name) identifier: must match $identRegex"
    }
}

if (-not $ConfirmDestructive) {
    throw "[REFUSED] Destructive restore blocked by default. Re-run with -ConfirmDestructive after verifying target '$Container/$TargetDatabase'."
}

$normDb = $TargetDatabase.Trim().ToLowerInvariant()
if (($normDb -eq "orynx" -or $normDb -eq "postgres" -or $normDb -like "*prod*") -and (-not $AllowPrimaryDb)) {
    throw "[REFUSED] Target database '$TargetDatabase' is protected. Pass -AllowPrimaryDb explicitly to restore into primary/production DB."
}

$verifyScript = Join-Path $PSScriptRoot "pg-verify.ps1"
& $verifyScript -DumpFile $DumpFile -Container $Container
if ($LASTEXITCODE -ne 0) {
    throw "Backup verification failed; aborting restore."
}

$resolved = (Resolve-Path -LiteralPath $DumpFile).Path
if ($resolved -match '[&|;<>`$"]') {
    throw "Dump file path contains unsafe shell metacharacters"
}

$sw = [System.Diagnostics.Stopwatch]::StartNew()
Write-Output "[INFO] Restoring $resolved into $Container/$TargetDatabase..."
cmd /c "docker exec -i $Container pg_restore -U $User -d $TargetDatabase --clean --if-exists --no-owner --no-privileges --exit-on-error < `"$resolved`""
if ($LASTEXITCODE -ne 0) {
    throw "pg_restore failed with exit code $LASTEXITCODE"
}
$sw.Stop()
Write-Output "[OK] Restore completed into $Container/$TargetDatabase in $($sw.ElapsedMilliseconds)ms"
