<#
.SYNOPSIS
    OrynX PostgreSQL Backup Retention Utility (Step 37).
.DESCRIPTION
    Prunes backups older than -MaxAgeDays while always retaining at least -KeepMin most recent backups.
#>
param(
    [string]$BackupDir = ".\backups\postgres",
    [int]$KeepMin = 7,
    [int]$MaxAgeDays = 14,
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $BackupDir)) {
    Write-Output "[INFO] Backup directory does not exist: $BackupDir (nothing to prune)"
    exit 0
}

$dumps = Get-ChildItem -LiteralPath $BackupDir -Filter "*.dump" | Sort-Object LastWriteTimeUtc -Descending
$cutoff = (Get-Date).ToUniversalTime().AddDays(-$MaxAgeDays)
$pruned = 0

for ($i = 0; $i -lt $dumps.Count; $i++) {
    if ($i -lt $KeepMin) { continue }
    $d = $dumps[$i]
    if ($d.LastWriteTimeUtc -le $cutoff) {
        $base = $d.FullName -replace '\.dump$', ''
        if ($DryRun) {
            Write-Output "[DRY-RUN] Would prune: $base.{dump,sha256,manifest.json}"
        } else {
            Remove-Item -Force -ErrorAction SilentlyContinue "$base.dump", "$base.sha256", "$base.manifest.json"
            Write-Output "[PRUNED] $base.{dump,sha256,manifest.json}"
        }
        $pruned++
    }
}

Write-Output "[OK] Retention check complete: total=$($dumps.Count) keep_min=$KeepMin pruned=$pruned dry_run=$DryRun"
