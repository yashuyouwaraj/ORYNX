<#
.SYNOPSIS
    OrynX PostgreSQL Safe Restore Script (Step 37).
.DESCRIPTION
    Refuses destructive restoration by default. Requires -ConfirmDestructive and
    verifies backup integrity before restoring. Protects primary database 'orynx'
    unless -AllowPrimaryDb is explicitly supplied.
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

if (-not $ConfirmDestructive) {
    throw "[REFUSED] Destructive restore blocked by default. Re-run with -ConfirmDestructive after verifying target '$Container/$TargetDatabase'."
}

if (($TargetDatabase -eq "orynx") -and (-not $AllowPrimaryDb)) {
    throw "[REFUSED] Target database 'orynx' is protected. Pass -AllowPrimaryDb explicitly to restore into primary DB."
}

$verifyScript = Join-Path $PSScriptRoot "pg-verify.ps1"
& $verifyScript -DumpFile $DumpFile -Container $Container
if ($LASTEXITCODE -ne 0) {
    throw "Backup verification failed; aborting restore."
}

$resolved = (Resolve-Path -LiteralPath $DumpFile).Path
$sw = [System.Diagnostics.Stopwatch]::StartNew()
Write-Output "[INFO] Restoring $resolved into $Container/$TargetDatabase..."
cmd /c "docker exec -i $Container pg_restore -U $User -d $TargetDatabase --clean --if-exists --no-owner --no-privileges --exit-on-error < `"$resolved`""
if ($LASTEXITCODE -ne 0) {
    throw "pg_restore failed with exit code $LASTEXITCODE"
}
$sw.Stop()
Write-Output "[OK] Restore completed into $Container/$TargetDatabase in $($sw.ElapsedMilliseconds)ms"
