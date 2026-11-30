<#
.SYNOPSIS
    OrynX Isolated Live Multi-Container Release Verification Suite (Step 38).
.DESCRIPTION
    Spins up a completely isolated Compose project (orynx-relverify-<ts>) on
    non-colliding host ports (18080 / 13000) with multi-instance Execution,
    executes Step 37 smoke tests, cross-service security boundary checks,
    live end-to-end workflow execution, and a controlled execution-instance
    stop/failover/restart recovery experiment, then tears down ONLY its own
    isolated containers, networks, and volumes.
#>
param(
    [int]$GatewayPort = 18080,
    [int]$FrontendPort = 13000,
    [int]$StartupTimeoutSec = 180,
    [switch]$Build
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddHHmmss")
$project = "orynx-relverify-$ts"
$gatewayUrl = "http://127.0.0.1:$GatewayPort"
$frontendUrl = "http://127.0.0.1:$FrontendPort"

# Disposable per-run random credentials using CSPRNG (never read or modify .env; never logged)
$rngBytes = New-Object byte[] 16
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($rngBytes)
$randHex = ($rngBytes | ForEach-Object { $_.ToString("x2") }) -join ""
$env:POSTGRES_DB = "orynx_relverify"
$env:POSTGRES_USER = "postgres"
$env:POSTGRES_PASSWORD = "pg-$randHex"
$env:SPRING_DATASOURCE_USERNAME = "postgres"
$env:SPRING_DATASOURCE_PASSWORD = "pg-$randHex"
$env:JWT_SECRET = "relverify-jwt-secret-$randHex-38!!"
$env:NVIDIA_API_KEY = "relverify-placeholder-nvidia-key"
$env:OTEL_JAVAAGENT_ENABLED = "false"
$env:ORYNX_RELVERIFY_GATEWAY_PORT = "$GatewayPort"
$env:ORYNX_RELVERIFY_FRONTEND_PORT = "$FrontendPort"
$env:ORYNX_RELVERIFY_SUBNET = "172.29.38.0/24"
$env:ORYNX_MONITORING_NETWORK_PREFIX = "172.29.38."
$env:ORYNX_AUTH_BOOTSTRAP_ENABLED = "false"

# Step 39: Disposable RSA-2048 PKCS#8 private key (only injected into auth-service)
function AddBytes($list, [byte[]]$arr) { foreach ($b in $arr) { $list.Add($b) } }
function DerLen([int]$len) {
    if ($len -lt 128) { return ,([byte[]]@([byte]$len)) }
    $bytes = New-Object System.Collections.Generic.List[byte]
    $v = $len
    while ($v -gt 0) { $bytes.Insert(0, [byte]($v -band 0xFF)); $v = $v -shr 8 }
    $bytes.Insert(0, [byte](0x80 -bor $bytes.Count))
    return ,($bytes.ToArray())
}
function DerInt([byte[]]$unsigned) {
    $buf = New-Object System.Collections.Generic.List[byte]
    if ($unsigned[0] -ge 0x80) { $buf.Add(0x00) }
    AddBytes $buf $unsigned
    $out = New-Object System.Collections.Generic.List[byte]
    $out.Add(0x02); AddBytes $out (DerLen $buf.Count); AddBytes $out $buf.ToArray()
    return ,($out.ToArray())
}
function DerSeq([byte[]]$inner) {
    $out = New-Object System.Collections.Generic.List[byte]
    $out.Add(0x30); AddBytes $out (DerLen $inner.Length); AddBytes $out $inner
    return ,($out.ToArray())
}
$rsa = [System.Security.Cryptography.RSA]::Create(2048)
$p = $rsa.ExportParameters($true)
$rsaSeqInner = New-Object System.Collections.Generic.List[byte]
AddBytes $rsaSeqInner (DerInt ([byte[]]@(0)))
foreach ($part in @($p.Modulus, $p.Exponent, $p.D, $p.P, $p.Q, $p.DP, $p.DQ, $p.InverseQ)) {
    AddBytes $rsaSeqInner (DerInt $part)
}
$rsaSeq = DerSeq $rsaSeqInner.ToArray()
$algId = [byte[]]@(0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00)
$oct = New-Object System.Collections.Generic.List[byte]
$oct.Add(0x04); AddBytes $oct (DerLen $rsaSeq.Length); AddBytes $oct $rsaSeq
$pkcs8Inner = New-Object System.Collections.Generic.List[byte]
AddBytes $pkcs8Inner (DerInt ([byte[]]@(0)))
AddBytes $pkcs8Inner $algId
AddBytes $pkcs8Inner $oct.ToArray()
$pkcs8B64 = [Convert]::ToBase64String((DerSeq $pkcs8Inner.ToArray()))
$env:ORYNX_AUTH_JWT_PRIVATE_KEY_PEM = "-----BEGIN PRIVATE KEY-----`n$pkcs8B64`n-----END PRIVATE KEY-----"
$env:ORYNX_AUTH_JWT_ACTIVE_KEY_ID = "relverify-key-$ts"
$env:ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED = "false"
$env:ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED = "false"
$env:ORYNX_JWT_LEGACY_HS256_ENABLED = "false"

$composeArgs = @(
    "-p", $project,
    "-f", (Join-Path $repoRoot "docker-compose.yml"),
    "-f", (Join-Path $repoRoot "docker-compose.multi-execution.yml"),
    "-f", (Join-Path $repoRoot "docker-compose.release-verify.yml")
)

try {
    Write-Output "=== OrynX Isolated Live Release Verification (project=$project) ==="
    $upArgs = @("up", "-d")
    if ($Build) { $upArgs += "--build" }
    & docker compose @composeArgs @upArgs
    if ($LASTEXITCODE -ne 0) { throw "docker compose up failed" }

    Write-Output "[1/5] Waiting for all core services to report healthy (timeout=${StartupTimeoutSec}s)..."
    $deadline = (Get-Date).AddSeconds($StartupTimeoutSec)
    $requiredServices = @("postgres", "redis", "kafka", "auth-service", "orchestrator-service", "planning-service", "execution-service", "execution-service-2", "gateway-service", "frontend")
    while ($true) {
        $psJson = & docker compose @composeArgs ps --format json | ConvertFrom-Json
        $healthyCount = 0
        foreach ($svc in $requiredServices) {
            $match = $psJson | Where-Object { $_.Service -eq $svc -and $_.Health -eq "healthy" }
            if ($match) { $healthyCount++ }
        }
        if ($healthyCount -eq $requiredServices.Count) { break }
        if ((Get-Date) -ge $deadline) {
            & docker compose @composeArgs ps
            throw "Timed out waiting for all $($requiredServices.Count) services to become healthy (healthy=$healthyCount)"
        }
        Start-Sleep -Seconds 3
    }
    Write-Output "[PASS] All $($requiredServices.Count) isolated containers healthy (including execution-service & execution-service-2)"

    Write-Output "[2/5] Running Step 37 hardened smoke test against isolated Gateway ($gatewayUrl)..."
    & (Join-Path $repoRoot "scripts\smoke\smoke-test.ps1") -GatewayUrl $gatewayUrl -TimeoutSeconds 60 -AllowLocalhost
    if ($LASTEXITCODE -ne 0) { throw "Smoke test failed" }

    Write-Output "[3/5] Running cross-service security boundary & frontend reachability checks..."
    $feResp = Invoke-WebRequest -Uri "$frontendUrl/" -UseBasicParsing -TimeoutSec 10
    if ($feResp.StatusCode -ne 200) { throw "Frontend returned HTTP $($feResp.StatusCode)" }
    Write-Output "[PASS] Frontend reachable on $frontendUrl/ (HTTP 200)"

    # Unauthenticated protected endpoint -> 401
    $anonBlocked = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows" -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 401) { $anonBlocked = $true } }
    if (-not $anonBlocked) { throw "Expected 401 for unauthenticated /api/v1/workflows" }

    # Sensitive Actuator /actuator/env -> 404/401/403 (never 200)
    $actBlocked = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/actuator/env" -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -in @(401, 403, 404)) { $actBlocked = $true } }
    if (-not $actBlocked) { throw "Expected /actuator/env to be blocked" }

    # Register ordinary USER and verify ADMIN endpoints return 403
    $userEmail = "relverify-user-$ts@orynx.local"
    $userPass = "RelVerify-Strong-Passphrase-$ts!"
    $credJson = @{ email = $userEmail; password = $userPass } | ConvertTo-Json
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/register" -Method Post -ContentType "application/json" -Body $credJson | Out-Null
    $tok = (Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/login" -Method Post -ContentType "application/json" -Body $credJson).data
    $hdrs = @{ Authorization = "Bearer $tok" }

    $adminBlocked = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/admin/outbox/orchestrator/summary" -Headers $hdrs -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 403) { $adminBlocked = $true } }
    if (-not $adminBlocked) { throw "Expected 403 for USER on /api/v1/admin/outbox/orchestrator/summary" }

    # Malformed JWT -> 401
    $malformedBlocked = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows" -Headers @{ Authorization = "Bearer malformed.jwt.token" } -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 401) { $malformedBlocked = $true } }
    if (-not $malformedBlocked) { throw "Expected 401 for malformed JWT on /api/v1/workflows" }

    # Step 39: Verify JWKS endpoint, RS256 kid header, and distributed Redis revocation across services
    $jwks = Invoke-RestMethod -Uri "$gatewayUrl/.well-known/jwks.json" -Method Get -TimeoutSec 5
    if (-not $jwks.keys -or $jwks.keys.Count -lt 1) { throw "JWKS endpoint returned zero keys" }
    $jwk0 = $jwks.keys[0]
    if ($jwk0.kty -ne "RSA" -or $jwk0.alg -ne "RS256" -or -not $jwk0.kid) { throw "JWKS key missing RSA/RS256/kid" }
    if ($jwk0.PSObject.Properties.Name -contains "d" -or $jwk0.PSObject.Properties.Name -contains "p" -or $jwk0.PSObject.Properties.Name -contains "q") {
        throw "SECURITY VIOLATION: JWKS exposed private key parameters"
    }
    $hdrSeg = ($tok.Split(".")[0]).Replace("-", "+").Replace("_", "/")
    switch ($hdrSeg.Length % 4) { 2 { $hdrSeg += "==" } 3 { $hdrSeg += "=" } }
    $jwtHdr = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($hdrSeg)) | ConvertFrom-Json
    if ($jwtHdr.alg -ne "RS256" -or $jwtHdr.kid -ne $jwk0.kid) {
        throw "Expected RS256 JWT with kid=$($jwk0.kid), got alg=$($jwtHdr.alg) kid=$($jwtHdr.kid)"
    }
    # Verify distributed logout revocation blocks orchestrator-service via Gateway + Redis
    $revEmail = "relverify-rev-$ts@orynx.local"
    $revCred = @{ email = $revEmail; password = $userPass } | ConvertTo-Json
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/register" -Method Post -ContentType "application/json" -Body $revCred | Out-Null
    $revTok = (Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/login" -Method Post -ContentType "application/json" -Body $revCred).data
    $revHdrs = @{ Authorization = "Bearer $revTok" }
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows" -Headers $revHdrs -Method Get -TimeoutSec 5 | Out-Null
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/logout" -Headers $revHdrs -Method Post -TimeoutSec 5 | Out-Null
    $revokedRejected = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows" -Headers $revHdrs -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 401) { $revokedRejected = $true } }
    if (-not $revokedRejected) { throw "Expected revoked JWT to be rejected with 401 on /api/v1/workflows" }

    # Step 39 Prompt 2 adversarial checks: alg=none and HS256 downgrade rejected with 401
    $algNoneHdr = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes('{"alg":"none","typ":"JWT"}')).TrimEnd('=').Replace('+','-').Replace('/','_')
    $algNoneBody = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes('{"sub":"attacker@orynx.local","userId":1,"role":"ADMIN","iss":"orynx-auth","aud":"orynx-platform","exp":4102444800}')).TrimEnd('=').Replace('+','-').Replace('/','_')
    $algNoneRejected = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows" -Headers @{ Authorization = "Bearer $algNoneHdr.$algNoneBody." } -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 401) { $algNoneRejected = $true } }
    if (-not $algNoneRejected) { throw "Expected alg=none JWT to be rejected with 401" }

    $hsHdr = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes('{"alg":"HS256","typ":"JWT"}')).TrimEnd('=').Replace('+','-').Replace('/','_')
    $hsRejected = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows" -Headers @{ Authorization = "Bearer $hsHdr.$algNoneBody.fakesig" } -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -eq 401) { $hsRejected = $true } }
    if (-not $hsRejected) { throw "Expected HS256 downgrade JWT to be rejected with 401" }

    Write-Output "[PASS] Security boundaries & Step 39 RS256/JWKS/Redis-revocation verified (anon=401, malformed=401, alg=none/HS256=401, actuator/env blocked, USER->admin=403, kid=$($jwk0.kid), distributed-logout=401)"

    Write-Output "[4/5] Running live end-to-end DAG workflow creation, execution, completion & ownership checks..."
    $wfReq = @{
        name  = "relverify-wf-$ts"
        goal  = "Step 38 live DAG release verification"
        tasks = @(
            @{ taskKey = "step-a"; name = "Step A"; taskType = "NOOP" },
            @{ taskKey = "step-b"; name = "Step B (Fan-out 1)"; taskType = "NOOP"; dependsOn = @("step-a") },
            @{ taskKey = "step-c"; name = "Step C (Fan-out 2)"; taskType = "NOOP"; dependsOn = @("step-a") },
            @{ taskKey = "step-d"; name = "Step D (Join)"; taskType = "NOOP"; dependsOn = @("step-b", "step-c") }
        )
    } | ConvertTo-Json -Depth 5
    $wfCreated = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows" -Method Post -Headers $hdrs -ContentType "application/json" -Body $wfReq
    $wfId = $wfCreated.id
    if (-not $wfId) { throw "Failed to create workflow" }

    # Verify cross-user ownership isolation
    $otherEmail = "relverify-other-$ts@orynx.local"
    $otherCred = @{ email = $otherEmail; password = $userPass } | ConvertTo-Json
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/register" -Method Post -ContentType "application/json" -Body $otherCred | Out-Null
    $otherTok = (Invoke-RestMethod -Uri "$gatewayUrl/api/v1/users/login" -Method Post -ContentType "application/json" -Body $otherCred).data
    $otherHdrs = @{ Authorization = "Bearer $otherTok" }
    $ownerBlocked = $false
    try { Invoke-WebRequest -Uri "$gatewayUrl/api/v1/workflows/$wfId" -Headers $otherHdrs -UseBasicParsing -TimeoutSec 5 | Out-Null }
    catch { if ($_.Exception.Response.StatusCode.value__ -in @(403, 404)) { $ownerBlocked = $true } }
    if (-not $ownerBlocked) { throw "Cross-user ownership check failed for workflow $wfId" }

    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId/start" -Method Patch -Headers $hdrs | Out-Null
    $wfDone = $false
    $wfDeadline = (Get-Date).AddSeconds(90)
    $finalStatus = ""
    while ((Get-Date) -lt $wfDeadline) {
        $wfState = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId" -Headers $hdrs
        $finalStatus = $wfState.status
        if ($finalStatus -eq "COMPLETED") { $wfDone = $true; break }
        if ($finalStatus -in @("FAILED", "CANCELLED")) { throw "Workflow $wfId ended in unexpected status $finalStatus" }
        Start-Sleep -Seconds 1
    }
    if (-not $wfDone) {
        Write-Output "=== DIAGNOSTICS: orchestrator-service / execution-service logs ==="
        & docker compose @composeArgs logs --tail 300 orchestrator-service execution-service execution-service-2 |
            Select-String -Pattern "workflow-completed|ExecutionEventConsumer|Outbox|ERROR|WARN|Workflow 2|COMPLETED|FAILED" |
            Select-Object -Last 60
        throw "Workflow $wfId did not complete within 90s (last status=$finalStatus)"
    }

    $tasksPage = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId/tasks" -Headers $hdrs
    $execPage = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId/executions" -Headers $hdrs
    if ($tasksPage.content.Count -ne 4) { throw "Expected 4 tasks for diamond DAG $wfId, got $($tasksPage.content.Count)" }
    $incompleteTasks = $tasksPage.content | Where-Object { $_.status -ne "COMPLETED" }
    if ($incompleteTasks) { throw "Not all tasks in diamond DAG $wfId reached COMPLETED" }
    if ($execPage.content.Count -lt 1) { throw "Expected >= 1 execution record for $wfId" }

    # Control-plane cancellation state transition check
    $cancelReq = @{ name = "relverify-cancel-$ts"; goal = "Verify cancel transition"; tasks = @(@{ taskKey = "c1"; name = "Cancel Task"; taskType = "NOOP" }) } | ConvertTo-Json -Depth 4
    $cancelWf = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows" -Method Post -Headers $hdrs -ContentType "application/json" -Body $cancelReq
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$($cancelWf.id)/cancel" -Method Patch -Headers $hdrs | Out-Null
    $cancelCheck = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$($cancelWf.id)" -Headers $hdrs
    if ($cancelCheck.status -ne "CANCELLED") { throw "Expected CANCELLED status for workflow $($cancelWf.id), got $($cancelCheck.status)" }
    Write-Output "[PASS] Diamond DAG workflow id=$wfId COMPLETED (tasks=4/4 COMPLETED, executions=$($execPage.content.Count), ownership=enforced, cancel=CANCELLED)"

    Write-Output "[5/5] Controlled multi-instance execution failover & recovery experiment..."
    & docker compose @composeArgs stop execution-service-2 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Failed to stop execution-service-2" }

    $wfReq2 = @{
        name  = "relverify-failover-$ts"
        goal  = "Verify surviving execution instance completes workflow during peer stop"
        tasks = @(
            @{ taskKey = "failover-1"; name = "Failover Task 1"; taskType = "NOOP" },
            @{ taskKey = "failover-2"; name = "Failover Task 2"; taskType = "NOOP"; dependsOn = @("failover-1") }
        )
    } | ConvertTo-Json -Depth 5
    $wfCreated2 = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows" -Method Post -Headers $hdrs -ContentType "application/json" -Body $wfReq2
    $wfId2 = $wfCreated2.id
    Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId2/start" -Method Patch -Headers $hdrs | Out-Null

    $wf2Done = $false
    $wf2Deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $wf2Deadline) {
        $wf2State = Invoke-RestMethod -Uri "$gatewayUrl/api/v1/workflows/$wfId2" -Headers $hdrs
        if ($wf2State.status -eq "COMPLETED") { $wf2Done = $true; break }
        if ($wf2State.status -in @("FAILED", "CANCELLED")) { throw "Failover workflow $wfId2 ended in $($wf2State.status)" }
        Start-Sleep -Seconds 1
    }
    if (-not $wf2Done) { throw "Failover workflow $wfId2 did not complete on surviving execution-service" }

    & docker compose @composeArgs start execution-service-2 | Out-Null
    $recDeadline = (Get-Date).AddSeconds(60)
    $recovered = $false
    while ((Get-Date) -lt $recDeadline) {
        $ps2 = & docker compose @composeArgs ps --format json | ConvertFrom-Json
        if ($ps2 | Where-Object { $_.Service -eq "execution-service-2" -and $_.Health -eq "healthy" }) { $recovered = $true; break }
        Start-Sleep -Seconds 2
    }
    if (-not $recovered) { throw "execution-service-2 failed to recover to healthy state" }
    Write-Output "[PASS] Controlled failover & recovery verified (wfId2=$wfId2 COMPLETED during peer outage; execution-service-2 recovered healthy)"
    Write-Output "=== STEP 38 LIVE MULTI-CONTAINER RELEASE VERIFICATION PASSED ==="
} finally {
    $ErrorActionPreference = "Continue"
    Write-Output "[CLEANUP] Tearing down isolated project $project (developer live stack untouched)..."
    & docker compose @composeArgs down -v --remove-orphans 2>$null | Out-Null
}
