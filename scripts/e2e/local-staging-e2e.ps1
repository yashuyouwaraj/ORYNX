$ErrorActionPreference = "Stop"
$gw = "http://localhost:8080"
$fe = "http://localhost:3000"
$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddHHmmss")
$email = "e2e-local-$ts@orynx.local"
$pass = "OrynX-E2E-Pass-$ts!"

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Url,
        [object]$Body = $null,
        [hashtable]$Headers = @{}
    )
    $params = @{
        Method      = $Method
        Uri         = $Url
        Headers     = $Headers
        UseBasicParsing = $true
        TimeoutSec  = 20
    }
    if ($null -ne $Body) {
        $params.ContentType = "application/json"
        if ($Body -is [string]) {
            $params.Body = $Body
        } else {
            $params.Body = ($Body | ConvertTo-Json -Depth 12 -Compress)
        }
    }
    $resp = Invoke-WebRequest @params
    if ([string]::IsNullOrWhiteSpace($resp.Content)) { return $null }
    return ($resp.Content | ConvertFrom-Json)
}

function Unwrap-Data($obj) {
    if ($null -ne $obj -and $null -ne $obj.PSObject.Properties["data"] -and $null -ne $obj.data) {
        return $obj.data
    }
    return $obj
}

function Wait-ExecutionTerminal {
    param([long]$WfId, [long]$ExecId, [hashtable]$AuthHeaders, [int]$MaxSec = 60)
    $deadline = (Get-Date).AddSeconds($MaxSec)
    while ((Get-Date) -lt $deadline) {
        $res = Unwrap-Data (Invoke-Api -Method "GET" -Url "$gw/api/v1/workflows/$WfId/executions/$ExecId" -Headers $AuthHeaders)
        if ($res.status -in @("COMPLETED", "FAILED", "CANCELLED")) {
            return $res
        }
        Start-Sleep -Milliseconds 700
    }
    throw "Execution $ExecId for workflow $WfId did not reach terminal state within ${MaxSec}s"
}

function Wait-ExecutionStatus {
    param([long]$WfId, [long]$ExecId, [hashtable]$AuthHeaders, [string]$TargetStatus, [int]$MaxSec = 30)
    $deadline = (Get-Date).AddSeconds($MaxSec)
    while ((Get-Date) -lt $deadline) {
        $res = Unwrap-Data (Invoke-Api -Method "GET" -Url "$gw/api/v1/workflows/$WfId/executions/$ExecId" -Headers $AuthHeaders)
        if ($res.status -eq $TargetStatus) {
            return $res
        }
        if ($res.status -in @("FAILED", "CANCELLED")) {
            throw "Execution $ExecId entered $($res.status) while waiting for $TargetStatus"
        }
        Start-Sleep -Milliseconds 500
    }
    throw "Execution $ExecId did not reach $TargetStatus within ${MaxSec}s"
}

# 0. Register & Login
Invoke-Api -Method "POST" -Url "$gw/api/v1/users/register" -Body @{ email = $email; password = $pass } | Out-Null
$login = Invoke-Api -Method "POST" -Url "$gw/api/v1/users/login" -Body @{ email = $email; password = $pass }
$jwt = $login.data
if ([string]::IsNullOrWhiteSpace($jwt)) { throw "Empty JWT from login" }
$auth = @{ Authorization = "Bearer $jwt" }
Write-Output "[OK] Registered & authenticated local E2E user ($email)"

# ------------------------------------------------------------------------------
# LIVE E2E 1: Manual Idempotency + DATA_MAP -> IF_ELSE -> approve/reject -> MERGE
# ------------------------------------------------------------------------------
$wf1Body = @{
    name  = "Live E2E1 Conditional $ts"
    goal  = "Verify manual idempotency + DATA_MAP + IF_ELSE + MERGE"
    tasks = @(
        @{
            taskKey = "map1"; name = "Map Score"; taskType = "DATA_MAP"; executionOrder = 1
            config  = @{ mappings = @(@{ target = "score"; source = "{{input.rawScore}}"; type = "NUMBER" }) }
        },
        @{
            taskKey = "if1"; name = "Check Score"; taskType = "IF_ELSE"; executionOrder = 2; dependsOn = @("map1")
            config  = @{ condition = @{ left = "{{tasks.map1.output.score}}"; operator = "GTE"; right = 80 } }
        },
        @{
            taskKey = "approve"; name = "Approve"; taskType = "DATA_MAP"; executionOrder = 3; dependsOn = @("if1")
            when    = @{ left = "{{tasks.if1.output.result}}"; operator = "EQ"; right = $true }
            config  = @{ mappings = @(@{ target = "decision"; source = "APPROVED"; type = "STRING" }) }
        },
        @{
            taskKey = "reject"; name = "Reject"; taskType = "DATA_MAP"; executionOrder = 4; dependsOn = @("if1")
            when    = @{ left = "{{tasks.if1.output.result}}"; operator = "EQ"; right = $false }
            config  = @{ mappings = @(@{ target = "decision"; source = "REJECTED"; type = "STRING" }) }
        },
        @{
            taskKey = "merge1"; name = "Merge Outcome"; taskType = "MERGE"; executionOrder = 5
            dependsOn = @("approve", "reject"); joinPolicy = "ANY_SUCCESS"
            config  = @{ mode = "COMBINE_OBJECTS" }
        }
    )
}
$wf1 = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wf1Body)
$wf1Id = $wf1.id

$idempHeaders = @{ Authorization = "Bearer $jwt"; "Idempotency-Key" = "live-e2e1-$ts" }
$ex1a = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$wf1Id/executions" -Headers $idempHeaders -Body @{ input = @{ rawScore = "92" } })
$ex1b = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$wf1Id/executions" -Headers $idempHeaders -Body @{ input = @{ rawScore = "92" } })
if ($ex1a.id -ne $ex1b.id) { throw "Idempotency replay returned different executionId: $($ex1a.id) vs $($ex1b.id)" }

$done1 = Wait-ExecutionTerminal -WfId $wf1Id -ExecId $ex1a.id -AuthHeaders $auth
if ($done1.status -ne "COMPLETED") { throw "E2E1 failed with status $($done1.status)" }
$tasks1 = Unwrap-Data (Invoke-Api -Method "GET" -Url "$gw/api/v1/workflows/$wf1Id/executions/$($ex1a.id)/tasks" -Headers $auth)
$approveState = ($tasks1 | Where-Object { $_.taskKey -eq "approve" }).status
$rejectState = ($tasks1 | Where-Object { $_.taskKey -eq "reject" }).status
$mergeState = ($tasks1 | Where-Object { $_.taskKey -eq "merge1" }).status
Write-Output "[PASS] LIVE E2E1: wfId=$wf1Id execId=$($ex1a.id) (idempReplay=$($ex1b.id)) triggerSource=$($done1.triggerSource) status=$($done1.status) approve=$approveState reject=$rejectState merge1=$mergeState"

# ------------------------------------------------------------------------------
# LIVE E2E 2A: CSV_PARSE -> LOOP -> DATA_MAP
# ------------------------------------------------------------------------------
$wf2aBody = @{
    name  = "Live E2E2A CSV Loop $ts"
    goal  = "Verify CSV_PARSE + LOOP + DATA_MAP"
    tasks = @(
        @{
            taskKey = "csv1"; name = "Parse CSV"; taskType = "CSV_PARSE"; executionOrder = 1
            config  = @{ csv = "{{input.csv}}"; hasHeader = $true }
        },
        @{
            taskKey = "loop1"; name = "Loop Rows"; taskType = "LOOP"; executionOrder = 2; dependsOn = @("csv1")
            config  = @{ items = "{{tasks.csv1.output.rows}}"; mode = "COLLECT"; maxIterations = 50 }
        },
        @{
            taskKey = "map1"; name = "Summarize"; taskType = "DATA_MAP"; executionOrder = 3; dependsOn = @("loop1")
            config  = @{ mappings = @(@{ target = "total"; source = "{{tasks.loop1.output.itemsProcessed}}"; type = "NUMBER" }) }
        }
    )
}
$wf2a = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wf2aBody)
$ex2a = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$($wf2a.id)/executions" -Headers $auth -Body @{ input = @{ csv = "name,amt`n`"Alice, B.`",10`nBob,20" } })
$done2a = Wait-ExecutionTerminal -WfId $wf2a.id -ExecId $ex2a.id -AuthHeaders $auth
if ($done2a.status -ne "COMPLETED") { throw "E2E2A failed with status $($done2a.status)" }
Write-Output "[PASS] LIVE E2E2A (CSV+LOOP+MAP): wfId=$($wf2a.id) execId=$($ex2a.id) status=$($done2a.status)"

# ------------------------------------------------------------------------------
# LIVE E2E 2B: HTML_EXTRACT -> SWITCH
# ------------------------------------------------------------------------------
$wf2bBody = @{
    name  = "Live E2E2B HTML Switch $ts"
    goal  = "Verify HTML_EXTRACT + SWITCH"
    tasks = @(
        @{
            taskKey = "html1"; name = "Extract"; taskType = "HTML_EXTRACT"; executionOrder = 1
            config  = @{ html = "{{input.html}}"; selectors = @(@{ name = "tier"; selector = "span.badge"; mode = "ATTR"; attribute = "data-tier" }) }
        },
        @{
            taskKey = "sw1"; name = "Switch"; taskType = "SWITCH"; executionOrder = 2; dependsOn = @("html1")
            config  = @{ value = "{{tasks.html1.output.tier}}"; cases = @(@{ name = "gold_case"; equals = "GOLD" }) }
        }
    )
}
$wf2b = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wf2bBody)
$ex2b = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$($wf2b.id)/executions" -Headers $auth -Body @{ input = @{ html = "<div><script>alert(1)</script><span class='badge' data-tier='GOLD'>VIP</span></div>" } })
$done2b = Wait-ExecutionTerminal -WfId $wf2b.id -ExecId $ex2b.id -AuthHeaders $auth
if ($done2b.status -ne "COMPLETED") { throw "E2E2B failed with status $($done2b.status)" }
Write-Output "[PASS] LIVE E2E2B (HTML+SWITCH): wfId=$($wf2b.id) execId=$($ex2b.id) status=$($done2b.status)"

# ------------------------------------------------------------------------------
# LIVE E2E 3: CALL_WORKFLOW (Parent -> Child via X-Service-Auth)
# ------------------------------------------------------------------------------
$childWfBody = @{
    name  = "Live E2E3 Child $ts"
    goal  = "Child workflow target"
    tasks = @(@{ taskKey = "c1"; name = "Child Step"; taskType = "NOOP"; executionOrder = 1; config = @{} })
}
$childWf = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $childWfBody)

$parentWfBody = @{
    name  = "Live E2E3 Parent $ts"
    goal  = "Parent CALL_WORKFLOW"
    tasks = @(@{
        taskKey = "cw1"; name = "Call Child"; taskType = "CALL_WORKFLOW"; executionOrder = 1
        config  = @{ targetWorkflowId = $childWf.id; input = @{ origin = "parent" } }
    })
}
$parentWf = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $parentWfBody)
$ex3 = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$($parentWf.id)/executions" -Headers $auth -Body @{})
$done3 = Wait-ExecutionTerminal -WfId $parentWf.id -ExecId $ex3.id -AuthHeaders $auth
if ($done3.status -ne "COMPLETED") { throw "E2E3 failed with status $($done3.status)" }
$children = @(Unwrap-Data (Invoke-Api -Method "GET" -Url "$gw/api/v1/workflows/$($parentWf.id)/executions/$($ex3.id)/children" -Headers $auth))
if ($children.Count -lt 1 -or $null -eq $children[0]) { throw "Expected child execution linked to parent $($ex3.id)" }
$childExec = $children[0]
$doneChild = Wait-ExecutionTerminal -WfId $childWf.id -ExecId $childExec.id -AuthHeaders $auth
Write-Output "[PASS] LIVE E2E3 (CALL_WORKFLOW): parentWfId=$($parentWf.id) parentExecId=$($ex3.id) childWfId=$($childWf.id) childExecId=$($childExec.id) chainDepth=$($childExec.chainDepth) triggerSource=$($childExec.triggerSource) childStatus=$($doneChild.status)"

# ------------------------------------------------------------------------------
# LIVE E2E 4: WAIT (15s) + execution-service Restart Recovery
# ------------------------------------------------------------------------------
$wf4Body = @{
    name  = "Live E2E4 Wait Restart $ts"
    goal  = "Verify WAIT + execution-service restart recovery"
    tasks = @(
        @{ taskKey = "w1"; name = "Wait 15s"; taskType = "WAIT"; executionOrder = 1; config = @{ durationSeconds = 15 } },
        @{ taskKey = "m1"; name = "After Wait"; taskType = "DATA_MAP"; executionOrder = 2; dependsOn = @("w1"); config = @{ mappings = @(@{ target = "resumed"; source = $true; type = "BOOLEAN" }) } }
    )
}
$wf4 = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wf4Body)
$ex4 = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$($wf4.id)/executions" -Headers $auth -Body @{})
$paused4 = Wait-ExecutionStatus -WfId $wf4.id -ExecId $ex4.id -AuthHeaders $auth -TargetStatus "PAUSED" -MaxSec 30
Write-Output "[OK] LIVE E2E4 entered PAUSED: wfId=$($wf4.id) execId=$($ex4.id); restarting execution-service..."

docker compose restart execution-service | Out-Null
for ($i = 0; $i -lt 45; $i++) {
    $hs = docker inspect -f "{{.State.Health.Status}}" orynx-execution-service-1 2>$null
    if ($hs -eq "healthy") { break }
    Start-Sleep -Seconds 2
}
$hsFinal = docker inspect -f "{{.State.Health.Status}}" orynx-execution-service-1 2>$null
if ($hsFinal -ne "healthy") { throw "execution-service did not become healthy after restart ($hsFinal)" }

$done4 = Wait-ExecutionTerminal -WfId $wf4.id -ExecId $ex4.id -AuthHeaders $auth -MaxSec 90
if ($done4.status -ne "COMPLETED") { throw "E2E4 did not complete after restart; status=$($done4.status)" }
Write-Output "[PASS] LIVE E2E4 (WAIT + Restart Recovery): wfId=$($wf4.id) execId=$($ex4.id) status=$($done4.status) execution-service=healthy"

# ------------------------------------------------------------------------------
# LIVE E2E 5: GitHub Connector Ingress (HMAC + Dedup) + Missing OAuth Guard
# ------------------------------------------------------------------------------
$conn = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/connections" -Headers $auth -Body @{
    provider = "GITHUB"; displayName = "Local E2E GitHub"; externalAccountId = "9988"; authType = "GITHUB_APP"; credentials = @{ installationId = "9988" }
})
$sub = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/subscriptions" -Headers $auth -Body @{
    connectionId = $conn.id; workflowId = $childWf.id; eventType = "issues.opened"
})
$subKey = $sub.subscriptionKey
$secret = $sub.signingSecret
$ghPayload = '{"action":"opened","issue":{"number":77,"title":"Local runtime issue"},"repository":{"full_name":"acme/orynx"}}'
$hmac = New-Object System.Security.Cryptography.HMACSHA256
$hmac.Key = [System.Text.Encoding]::UTF8.GetBytes($secret)
$sigBytes = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($ghPayload))
$sigHex = ([System.BitConverter]::ToString($sigBytes) -replace '-', '').ToLowerInvariant()
$ghHeaders = @{
    "X-GitHub-Event"    = "issues"
    "X-GitHub-Delivery" = "local-deliv-$ts"
    "X-Hub-Signature-256" = "sha256=$sigHex"
}
$ing1 = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/github/$subKey" -Headers $ghHeaders -Body $ghPayload
$ing2 = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/github/$subKey" -Headers $ghHeaders -Body $ghPayload
if (-not $ing2.duplicate -or $ing1.executionId -ne $ing2.executionId) {
    throw "Connector dedup mismatch: ing1=$($ing1.executionId) ing2=$($ing2.executionId) dup=$($ing2.duplicate)"
}
$done5 = Wait-ExecutionTerminal -WfId $childWf.id -ExecId $ing1.executionId -AuthHeaders $auth
Write-Output "[PASS] LIVE E2E5 (GitHub Ingress + Dedup): subId=$($sub.id) execId=$($ing1.executionId) dup=$($ing2.duplicate) status=$($done5.status)"

# Verify Google OAuth authorization is configured or fails cleanly.
$oauthConfigured = $false
$oauthBlocked = $false
try {
    $oauthResp = Invoke-RestMethod -Uri "$gw/api/v1/connectors/oauth/GMAIL/authorize" -Headers $auth -Method Get -TimeoutSec 20
    if ($oauthResp.authorizationUrl -match '^https://accounts\.google\.com/') {
        $oauthConfigured = $true
    }
} catch {
    if ($_.Exception.Response -and $_.Exception.Response.StatusCode.value__ -eq 400) {
        $oauthBlocked = $true
    }
}
if (-not $oauthConfigured -and -not $oauthBlocked) {
    throw "Google OAuth authorization neither returned a Google URL nor a clean HTTP 400"
}
if ($oauthConfigured) {
    Write-Output "[PASS] Google OAuth authorization URL generated; live account consent remains external"
} else {
    Write-Output "[PASS] Missing Google OAuth credentials rejected cleanly with HTTP 400"
}

# ------------------------------------------------------------------------------
# LIVE FRONTEND CHECKS
# ------------------------------------------------------------------------------
foreach ($route in @("/", "/workflows", "/designer", "/integrations")) {
    $r = Invoke-WebRequest -Uri "$fe$route" -UseBasicParsing -TimeoutSec 10
    if ($r.StatusCode -ne 200) { throw "Frontend route $route returned $($r.StatusCode)" }
}
Write-Output "[PASS] Frontend routes /, /workflows, /designer, /integrations returned HTTP 200"
Write-Output "=== ALL LIVE LOCAL STAGING E2E CHECKS PASSED ==="
