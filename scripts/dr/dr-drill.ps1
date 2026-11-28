<#
.SYNOPSIS
    OrynX Isolated PostgreSQL 17 Disaster Recovery Drill (Step 37).
.DESCRIPTION
    Spins up ephemeral source and destination postgres:17 containers, applies all
    OrynX Flyway SQL migrations (auth, orchestrator, execution), seeds fixtures,
    executes backup -> verify -> safety guard checks -> safe restore -> validation,
    measures backup & restore RTO, and cleans up ONLY its own ephemeral containers.
#>
$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddHHmmss")
$srcContainer = "orynx_dr_src_$ts"
$dstContainer = "orynx_dr_dst_$ts"
$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) "orynx-dr-drill-$ts"
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

try {
    Write-Output "=== OrynX Isolated PostgreSQL 17 DR Drill ($ts) ==="
    docker run -d --name $srcContainer -e POSTGRES_DB=orynx_drill -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=drill_secret postgres:17 | Out-Null
    docker run -d --name $dstContainer -e POSTGRES_DB=orynx_drill_restore -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=drill_secret postgres:17 | Out-Null

    foreach ($c in @($srcContainer, $dstContainer)) {
        $ready = $false
        for ($i = 0; $i -lt 30; $i++) {
            docker exec $c pg_isready -U postgres 2>$null | Out-Null
            if ($LASTEXITCODE -eq 0) { $ready = $true; break }
            Start-Sleep -Seconds 1
        }
        if (-not $ready) { throw "Container $c failed to become ready" }
    }

    Write-Output "[1/6] Applying OrynX Flyway SQL migrations (auth, orchestrator, execution) to source container..."
    $migrations = @(
        "services\auth-service\src\main\resources\db\migration\V1__init_auth_schema.sql",
        "services\auth-service\src\main\resources\db\migration\V2__add_auth_security_hardening.sql",
        "services\orchestrator-service\src\main\resources\db\migration\V1__init_orchestrator_schema.sql",
        "services\orchestrator-service\src\main\resources\db\migration\V2__add_orchestrator_outbox_events.sql",
        "services\execution-service\src\main\resources\db\migration\V1__init_execution_schema.sql",
        "services\execution-service\src\main\resources\db\migration\V2__add_execution_outbox_events.sql"
    )
    foreach ($rel in $migrations) {
        $sqlPath = Join-Path $repoRoot $rel
        cmd /c "docker exec -i $srcContainer psql -v ON_ERROR_STOP=1 -U postgres -d orynx_drill < `"$sqlPath`"" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Migration failed: $rel" }
    }

    Write-Output "[2/6] Seeding representative fixture records..."
    $seedSql = @"
INSERT INTO users (email, password, role, enabled) VALUES ('dr-admin@orynx.local', '$2a$10$dummyhashvalueforrecoverytestonly', 'ADMIN', TRUE);
INSERT INTO auth_role_audit (target_user_id, target_email, previous_role, new_role, initiated_by, action, reason, created_at)
VALUES (1, 'dr-admin@orynx.local', NULL, 'ADMIN', 'system:bootstrap', 'BOOTSTRAP_ADMIN', 'DR drill fixture', NOW());
INSERT INTO workflows (name, goal, status, user_id) VALUES ('dr-drill-workflow', 'Verify DR backup and restore', 'CREATED', 1);
"@
    $seedFile = Join-Path $tmpDir "seed.sql"
    Set-Content -LiteralPath $seedFile -Value $seedSql -Encoding UTF8
    cmd /c "docker exec -i $srcContainer psql -v ON_ERROR_STOP=1 -U postgres -d orynx_drill < `"$seedFile`"" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Fixture seeding failed" }

    Write-Output "[3/6] Creating backup & verifying integrity..."
    $swBackup = [System.Diagnostics.Stopwatch]::StartNew()
    & (Join-Path $PSScriptRoot "pg-backup.ps1") -Container $srcContainer -Database "orynx_drill" -User "postgres" -OutDir $tmpDir
    $swBackup.Stop()
    $dumpFile = (Get-ChildItem -LiteralPath $tmpDir -Filter "*.dump" | Select-Object -First 1).FullName
    & (Join-Path $PSScriptRoot "pg-verify.ps1") -DumpFile $dumpFile -Container $srcContainer

    Write-Output "[4/6] Verifying safety guards (refusal without confirmation & tampered checksum rejection)..."
    $unconfirmedBlocked = $false
    try {
        & (Join-Path $PSScriptRoot "pg-restore.ps1") -Container $dstContainer -DumpFile $dumpFile -TargetDatabase "orynx_drill_restore" -User "postgres" | Out-Null
    } catch {
        $unconfirmedBlocked = $true
    }
    if (-not $unconfirmedBlocked) { throw "Safety guard failed: unconfirmed restore was not blocked!" }

    $tamperedDump = Join-Path $tmpDir "tampered.dump"
    Copy-Item -LiteralPath $dumpFile -Destination $tamperedDump
    Copy-Item -LiteralPath ($dumpFile -replace '\.dump$', '.sha256') -Destination (Join-Path $tmpDir "tampered.sha256")
    Copy-Item -LiteralPath ($dumpFile -replace '\.dump$', '.manifest.json') -Destination (Join-Path $tmpDir "tampered.manifest.json")
    Add-Content -LiteralPath $tamperedDump -Value "corrupt" -NoNewline
    $tamperBlocked = $false
    try {
        & (Join-Path $PSScriptRoot "pg-verify.ps1") -DumpFile $tamperedDump -Container $dstContainer | Out-Null
    } catch {
        $tamperBlocked = $true
    }
    if (-not $tamperBlocked) { throw "Safety guard failed: tampered backup was not rejected!" }
    Write-Output "[PASS] Safety guards verified (unconfirmed restore blocked; tampered dump rejected)"

    Write-Output "[5/6] Restoring verified backup into isolated destination container..."
    $swRestore = [System.Diagnostics.Stopwatch]::StartNew()
    & (Join-Path $PSScriptRoot "pg-restore.ps1") -Container $dstContainer -DumpFile $dumpFile -TargetDatabase "orynx_drill_restore" -User "postgres" -ConfirmDestructive
    $swRestore.Stop()

    Write-Output "[6/6] Validating restored schema, tables, indexes, and fixture records..."
    $usersCnt = (docker exec $dstContainer psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM users WHERE email='dr-admin@orynx.local' AND role='ADMIN';").Trim()
    $auditCnt = (docker exec $dstContainer psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM auth_role_audit WHERE action='BOOTSTRAP_ADMIN';").Trim()
    $wfCnt = (docker exec $dstContainer psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM workflows WHERE name='dr-drill-workflow';").Trim()
    $uqIdx = (docker exec $dstContainer psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM pg_indexes WHERE indexname='uq_users_email_lower';").Trim()

    if ($usersCnt -ne "1" -or $auditCnt -ne "1" -or $wfCnt -ne "1" -or $uqIdx -ne "1") {
        throw "Post-restore validation mismatch: users=$usersCnt audit=$auditCnt workflows=$wfCnt uq_idx=$uqIdx"
    }

    Write-Output "=== DR DRILL PASSED ==="
    Write-Output "Measured backup duration:  $($swBackup.ElapsedMilliseconds)ms"
    Write-Output "Measured restore duration: $($swRestore.ElapsedMilliseconds)ms"
    Write-Output "Verified records: users=$usersCnt, auth_role_audit=$auditCnt, workflows=$wfCnt, uq_users_email_lower=$uqIdx"
} finally {
    docker rm -f $srcContainer $dstContainer 2>$null | Out-Null
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmpDir
}
