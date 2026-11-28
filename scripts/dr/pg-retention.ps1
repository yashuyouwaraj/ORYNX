<#
.SYNOPSIS
    OrynX PostgreSQL Backup Retention Utility (Step 37 — Hardened).
.DESCRIPTION
    Prunes backups older than -MaxAgeDays while preserving at least -KeepMin most recent backups.
    Refuses symlinks and enforces canonical containment within -BackupDir.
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

$resolvedDir = (Resolve-Path -LiteralPath $BackupDir).Path
$dumps = Get-ChildItem -LiteralPath $resolvedDir -Filter "*.dump" -File |
    Where-Object { -not $_.LinkType -and ($_.DirectoryName -eq $resolvedDir) } |
    Sort-Object LastWriteTimeUtc -Descending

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
            foreach ($ext in @(".dump", ".sha256", ".manifest.json")) {
                $target = "$base$ext"
                if (Test-Path -LiteralPath $target) {
                    $item = Get-Item -LiteralPath $target
                    if (-not $item.LinkType -and ($item.DirectoryName -eq $resolvedDir)) {
                        Remove-Item -LiteralPath $target -Force
                    }
                }
            }
            Write-Output "[PRUNED] $base.{dump,sha256,manifest.json}"
        }
        $pruned++
    }
}

Write-Output "[OK] Retention check complete: total=$($dumps.Count) keep_min=$KeepMin pruned=$pruned dry_run=$DryRun"
