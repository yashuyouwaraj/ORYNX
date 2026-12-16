$ErrorActionPreference = "Stop"
$gw = "http://localhost:8080"
$fe = "http://localhost:3000"
$ts = (Get-Date).ToUniversalTime().ToString("yyyyMMddHHmmss")
$email = "closure-$ts@orynx.local"
$pass = "OrynX-Closure-Pass-$ts!"

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Url,
        [object]$Body = $null,
        [hashtable]$Headers = @{}
    )
    $params = @{
        Method          = $Method
        Uri             = $Url
        Headers         = $Headers
        UseBasicParsing = $true
        TimeoutSec      = 20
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

function Expect-HttpStatus {
    param(
        [string]$Method,
        [string]$Url,
        [object]$Body = $null,
        [hashtable]$Headers = @{},
        [int[]]$ExpectedStatuses
    )
    try {
        $r = Invoke-Api -Method $Method -Url $Url -Body $Body -Headers $Headers
        throw "Expected HTTP $($ExpectedStatuses -join '/') for $Method $Url, but got 2xx"
    } catch {
        if ($_.Exception.Response) {
            $code = [int]$_.Exception.Response.StatusCode
            if ($code -in $ExpectedStatuses) { return $code }
            throw "Expected HTTP $($ExpectedStatuses -join '/') for $Method $Url, got $code"
        }
        throw
    }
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

function Hmac-Sha256Hex {
    param([string]$Secret, [string]$Message)
    $hmac = New-Object System.Security.Cryptography.HMACSHA256
    $hmac.Key = [System.Text.Encoding]::UTF8.GetBytes($Secret)
    $bytes = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($Message))
    return ([System.BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
}

# 0. Register & Login
Invoke-Api -Method "POST" -Url "$gw/api/v1/users/register" -Body @{ email = $email; password = $pass } | Out-Null
$login = Invoke-Api -Method "POST" -Url "$gw/api/v1/users/login" -Body @{ email = $email; password = $pass }
$jwt = $login.data
if ([string]::IsNullOrWhiteSpace($jwt)) { throw "Empty JWT from login" }
$auth = @{ Authorization = "Bearer $jwt" }
Write-Output "[OK] Registered & authenticated closure user ($email)"

# ------------------------------------------------------------------------------
# WORKFLOW F: General Webhook Trigger Lifecycle + Signature + Dedup + Disable
# ------------------------------------------------------------------------------
$wfFBody = @{
    name  = "Closure Workflow F Webhook $ts"
    goal  = "Verify general webhook trigger lifecycle"
    tasks = @(
        @{ taskKey = "dm1"; name = "Map Payload"; taskType = "DATA_MAP"; executionOrder = 1; config = @{ mappings = @(@{ target = "event"; source = "{{input.type}}"; type = "STRING" }) } },
        @{ taskKey = "if1"; name = "Check Event"; taskType = "IF_ELSE"; executionOrder = 2; dependsOn = @("dm1"); config = @{ condition = @{ left = "{{tasks.dm1.output.event}}"; operator = "EQ"; right = "order.paid" } } }
    )
}
$wfF = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wfFBody)
$trigKey = "wh-closure-$ts"
$whTrig = Invoke-Api -Method "POST" -Url "$gw/api/v1/webhooks/triggers" -Headers $auth -Body @{
    workflowId = $wfF.id; triggerKey = $trigKey; name = "Order Paid Hook"; eventType = "order.paid"
}
$whSecret = $whTrig.signingSecret
if ([string]::IsNullOrWhiteSpace($whSecret)) { throw "Webhook creation did not return one-time signingSecret" }

$whPayload = '{"type":"order.paid","orderId":"ORD-99"}'
$tsNow = [string][DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
# Invalid signature -> 401
Expect-HttpStatus -Method "POST" -Url "$gw/api/v1/webhooks/ingest/$trigKey" -Body $whPayload -Headers @{
    "X-Webhook-Signature" = "sha256=deadbeef"
    "X-Webhook-Timestamp" = $tsNow
    "X-Webhook-Delivery"  = "wh-deliv-$ts"
    "X-Webhook-Event"     = "order.paid"
} -ExpectedStatuses @(401) | Out-Null

# Valid signature -> 202 + execution COMPLETED
$whSig = "sha256=" + (Hmac-Sha256Hex -Secret $whSecret -Message "$tsNow.$whPayload")
$whHeaders = @{
    "X-Webhook-Signature" = $whSig
    "X-Webhook-Timestamp" = $tsNow
    "X-Webhook-Delivery"  = "wh-deliv-$ts"
    "X-Webhook-Event"     = "order.paid"
}
$whIng1 = Invoke-Api -Method "POST" -Url "$gw/api/v1/webhooks/ingest/$trigKey" -Body $whPayload -Headers $whHeaders
$whIng2 = Invoke-Api -Method "POST" -Url "$gw/api/v1/webhooks/ingest/$trigKey" -Body $whPayload -Headers $whHeaders
if (-not $whIng2.duplicate -or $whIng1.executionId -ne $whIng2.executionId) {
    throw "Webhook dedup failed: ing1=$($whIng1.executionId) ing2=$($whIng2.executionId) dup=$($whIng2.duplicate)"
}
$doneF = Wait-ExecutionTerminal -WfId $wfF.id -ExecId $whIng1.executionId -AuthHeaders $auth
if ($doneF.status -ne "COMPLETED" -or $doneF.triggerSource -ne "WEBHOOK") {
    throw "Workflow F unexpected state: status=$($doneF.status) triggerSource=$($doneF.triggerSource)"
}

# Disable trigger -> reject subsequent delivery; check delivery history; delete
Invoke-Api -Method "POST" -Url "$gw/api/v1/webhooks/triggers/$($whTrig.id)/disable" -Headers $auth | Out-Null
Expect-HttpStatus -Method "POST" -Url "$gw/api/v1/webhooks/ingest/$trigKey" -Body $whPayload -Headers @{
    "X-Webhook-Signature" = $whSig
    "X-Webhook-Timestamp" = $tsNow
    "X-Webhook-Delivery"  = "wh-deliv-disabled-$ts"
    "X-Webhook-Event"     = "order.paid"
} -ExpectedStatuses @(400, 403, 404, 409, 410, 422) | Out-Null
$whDelivPage = Invoke-Api -Method "GET" -Url "$gw/api/v1/webhooks/triggers/$($whTrig.id)/deliveries" -Headers $auth
Invoke-Api -Method "DELETE" -Url "$gw/api/v1/webhooks/triggers/$($whTrig.id)" -Headers $auth | Out-Null
Write-Output "[PASS] WORKFLOW F (Webhook): wfId=$($wfF.id) trigId=$($whTrig.id) execId=$($whIng1.executionId) triggerSource=$($doneF.triggerSource) status=$($doneF.status) deliveries=$($whDelivPage.totalElements)"

# ------------------------------------------------------------------------------
# WORKFLOW G: Form Submission Trigger (Public Metadata + Validation + Idempotency)
# ------------------------------------------------------------------------------
$wfGBody = @{
    name  = "Closure Workflow G Form $ts"
    goal  = "Verify Form submission trigger lifecycle"
    tasks = @(@{ taskKey = "dm1"; name = "Map Form"; taskType = "DATA_MAP"; executionOrder = 1; config = @{ mappings = @(@{ target = "email"; source = "{{input.form.email}}"; type = "STRING" }) } })
}
$wfG = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wfGBody)
$formKey = "form-closure-$ts"
$formTrig = Invoke-Api -Method "POST" -Url "$gw/api/v1/forms/triggers" -Headers $auth -Body @{
    workflowId = $wfG.id; formKey = $formKey; name = "Onboarding Form"; description = "Closure test form"
    fields = @(
        @{ name = "email"; label = "Work Email"; type = "EMAIL"; required = $true },
        @{ name = "amount"; label = "Amount"; type = "NUMBER"; required = $true }
    )
}
$pubMeta = Invoke-Api -Method "GET" -Url "$gw/api/v1/forms/public/$formKey"
if ($pubMeta.formKey -ne $formKey) { throw "Public form metadata mismatch" }

# Invalid email rejected -> 400
Expect-HttpStatus -Method "POST" -Url "$gw/api/v1/forms/submit/$formKey" -Body @{ email = "not-an-email"; amount = 100 } -ExpectedStatuses @(400) | Out-Null

# Valid submission + Idempotency-Key -> 202 + COMPLETED; replay -> duplicate=true
$formIdemp = @{ "Idempotency-Key" = "form-idemp-$ts" }
$sub1 = Invoke-Api -Method "POST" -Url "$gw/api/v1/forms/submit/$formKey" -Headers $formIdemp -Body @{ email = "ada@orynx.dev"; amount = 250 }
$sub2 = Invoke-Api -Method "POST" -Url "$gw/api/v1/forms/submit/$formKey" -Headers $formIdemp -Body @{ email = "ada@orynx.dev"; amount = 250 }
if (-not $sub2.duplicate -or $sub1.executionId -ne $sub2.executionId) {
    throw "Form dedup failed: sub1=$($sub1.executionId) sub2=$($sub2.executionId) dup=$($sub2.duplicate)"
}
$doneG = Wait-ExecutionTerminal -WfId $wfG.id -ExecId $sub1.executionId -AuthHeaders $auth
if ($doneG.status -ne "COMPLETED" -or $doneG.triggerSource -ne "FORM_SUBMISSION") {
    throw "Workflow G unexpected state: status=$($doneG.status) triggerSource=$($doneG.triggerSource)"
}

Invoke-Api -Method "POST" -Url "$gw/api/v1/forms/triggers/$($formTrig.id)/disable" -Headers $auth | Out-Null
Expect-HttpStatus -Method "POST" -Url "$gw/api/v1/forms/submit/$formKey" -Body @{ email = "ada@orynx.dev"; amount = 250 } -ExpectedStatuses @(400, 403, 404, 409, 410, 422) | Out-Null
Invoke-Api -Method "DELETE" -Url "$gw/api/v1/forms/triggers/$($formTrig.id)" -Headers $auth | Out-Null
Write-Output "[PASS] WORKFLOW G (Form): wfId=$($wfG.id) formId=$($formTrig.id) execId=$($sub1.executionId) triggerSource=$($doneG.triggerSource) status=$($doneG.status)"

# ------------------------------------------------------------------------------
# WORKFLOW H: Schedule / Cron Trigger (Validation + Pause/Resume + Live Fire)
# ------------------------------------------------------------------------------
$wfHBody = @{
    name  = "Closure Workflow H Cron $ts"
    goal  = "Verify cron schedule trigger live fire"
    tasks = @(@{ taskKey = "dm1"; name = "Map Cron"; taskType = "DATA_MAP"; executionOrder = 1; config = @{ mappings = @(@{ target = "ran"; source = $true; type = "BOOLEAN" }) } })
}
$wfH = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wfHBody)

# Invalid cron -> 400
Expect-HttpStatus -Method "POST" -Url "$gw/api/v1/schedules" -Headers $auth -Body @{
    workflowId = $wfH.id; name = "Bad Cron"; cronExpression = "not a cron"; timezone = "UTC"
} -ExpectedStatuses @(400) | Out-Null

# Valid cron (* * * * * = every minute, Spring 6-field or 5-field -> test 5-field first; if 400 fallback not needed if 5-field works)
$sched = Invoke-Api -Method "POST" -Url "$gw/api/v1/schedules" -Headers $auth -Body @{
    workflowId = $wfH.id; name = "Every Minute Closure $ts"; cronExpression = "0 * * * * *"; timezone = "UTC"; enabled = $true
}
$schedId = $sched.id
Invoke-Api -Method "POST" -Url "$gw/api/v1/schedules/$schedId/pause" -Headers $auth | Out-Null
Invoke-Api -Method "POST" -Url "$gw/api/v1/schedules/$schedId/resume" -Headers $auth | Out-Null

# Poll up to 75s for a real scheduled execution to fire
$schedExec = $null
$deadlineH = (Get-Date).AddSeconds(75)
while ((Get-Date) -lt $deadlineH) {
    $page = Invoke-Api -Method "GET" -Url "$gw/api/v1/schedules/$schedId/executions?page=0&size=5" -Headers $auth
    if ($page.content -and $page.content.Count -gt 0 -and $null -ne $page.content[0].executionId) {
        $schedExec = $page.content[0]
        break
    }
    Start-Sleep -Seconds 2
}
if ($null -eq $schedExec) {
    Invoke-Api -Method "DELETE" -Url "$gw/api/v1/schedules/$schedId" -Headers $auth | Out-Null
    throw "Schedule $schedId did not fire within 75s"
}
$doneH = Wait-ExecutionTerminal -WfId $wfH.id -ExecId $schedExec.executionId -AuthHeaders $auth
Invoke-Api -Method "DELETE" -Url "$gw/api/v1/schedules/$schedId" -Headers $auth | Out-Null
if ($doneH.status -ne "COMPLETED" -or $doneH.triggerSource -ne "SCHEDULE") {
    throw "Workflow H unexpected state: status=$($doneH.status) triggerSource=$($doneH.triggerSource)"
}
Write-Output "[PASS] WORKFLOW H (Schedule): wfId=$($wfH.id) schedId=$schedId execId=$($schedExec.executionId) triggerSource=$($doneH.triggerSource) status=$($doneH.status)"

# ------------------------------------------------------------------------------
# WORKFLOW D: GitHub pull_request.closed (merged=true) -> IF_ELSE
# ------------------------------------------------------------------------------
$wfDBody = @{
    name  = "Closure Workflow D GitHub PR $ts"
    goal  = "Verify GitHub pull_request.closed merged distinction"
    tasks = @(@{ taskKey = "if1"; name = "Check Merged"; taskType = "IF_ELSE"; executionOrder = 1; config = @{ condition = @{ left = "{{input.pullRequest.merged}}"; operator = "EQ"; right = $true } } })
}
$wfD = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body $wfDBody)
$ghConn = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/connections" -Headers $auth -Body @{
    provider = "GITHUB"; displayName = "Closure GitHub"; externalAccountId = "7777"; authType = "GITHUB_APP"; credentials = @{ installationId = "7777" }
}
$ghSub = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/subscriptions" -Headers $auth -Body @{
    connectionId = $ghConn.id; workflowId = $wfD.id; eventType = "pull_request.closed"
}
$prBody = '{"action":"closed","pull_request":{"number":12,"title":"Merge feature","merged":true},"repository":{"full_name":"acme/orynx"}}'
$prSig = "sha256=" + (Hmac-Sha256Hex -Secret $ghSub.signingSecret -Message $prBody)
$prIng = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/github/$($ghSub.subscriptionKey)" -Body $prBody -Headers @{
    "X-GitHub-Event"      = "pull_request"
    "X-GitHub-Delivery"   = "gh-pr-$ts"
    "X-Hub-Signature-256" = $prSig
}
$doneD = Wait-ExecutionTerminal -WfId $wfD.id -ExecId $prIng.executionId -AuthHeaders $auth
if ($doneD.status -ne "COMPLETED" -or $doneD.triggerSource -ne "CONNECTOR_GITHUB") {
    throw "Workflow D unexpected state: status=$($doneD.status) triggerSource=$($doneD.triggerSource)"
}
Write-Output "[PASS] WORKFLOW D (GitHub PR closed/merged): wfId=$($wfD.id) subId=$($ghSub.id) execId=$($prIng.executionId) triggerSource=$($doneD.triggerSource) status=$($doneD.status)"

# ------------------------------------------------------------------------------
# WORKFLOW E: Slack URL Verification + Signed Message + Dedup + Cleanup
# ------------------------------------------------------------------------------
$wfE = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body @{
    name = "Closure Workflow E Slack $ts"; goal = "Verify Slack message trigger"
    tasks = @(@{ taskKey = "dm1"; name = "Map Slack"; taskType = "DATA_MAP"; executionOrder = 1; config = @{ mappings = @(@{ target = "ok"; source = $true; type = "BOOLEAN" }) } })
})
$slConn = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/connections" -Headers $auth -Body @{
    provider = "SLACK"; displayName = "Closure Slack"; externalAccountId = "T999"; authType = "SIGNING_SECRET"; credentials = @{ teamId = "T999" }
}
$slSub = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/subscriptions" -Headers $auth -Body @{
    connectionId = $slConn.id; workflowId = $wfE.id; eventType = "slack.message.received"
}
$slTs = [string][DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$slChalBody = '{"type":"url_verification","challenge":"ch_closure"}'
$slChalSig = "v0=" + (Hmac-Sha256Hex -Secret $slSub.signingSecret -Message "v0:${slTs}:$slChalBody")
$chalResp = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/slack/$($slSub.subscriptionKey)" -Body $slChalBody -Headers @{
    "X-Slack-Request-Timestamp" = $slTs
    "X-Slack-Signature"         = $slChalSig
}
if ($chalResp.challenge -ne "ch_closure") { throw "Slack URL verification challenge failed" }

$slMsgBody = '{"type":"event_callback","event_id":"Ev_closure_' + $ts + '","event":{"type":"message","text":"deploy?"}}'
$slMsgSig = "v0=" + (Hmac-Sha256Hex -Secret $slSub.signingSecret -Message "v0:${slTs}:$slMsgBody")
$slIng1 = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/slack/$($slSub.subscriptionKey)" -Body $slMsgBody -Headers @{
    "X-Slack-Request-Timestamp" = $slTs
    "X-Slack-Signature"         = $slMsgSig
}
$slIng2 = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/ingress/slack/$($slSub.subscriptionKey)" -Body $slMsgBody -Headers @{
    "X-Slack-Request-Timestamp" = $slTs
    "X-Slack-Signature"         = $slMsgSig
}
if (-not $slIng2.duplicate -or $slIng1.executionId -ne $slIng2.executionId) { throw "Slack dedup failed" }
$doneE = Wait-ExecutionTerminal -WfId $wfE.id -ExecId $slIng1.executionId -AuthHeaders $auth
if ($doneE.status -ne "COMPLETED" -or $doneE.triggerSource -ne "CONNECTOR_SLACK") {
    throw "Workflow E unexpected state: status=$($doneE.status) triggerSource=$($doneE.triggerSource)"
}
Invoke-Api -Method "DELETE" -Url "$gw/api/v1/connectors/connections/$($slConn.id)" -Headers $auth | Out-Null
Write-Output "[PASS] WORKFLOW E (Slack): subId=$($slSub.id) execId=$($slIng1.executionId) triggerSource=$($doneE.triggerSource) status=$($doneE.status) (cleaned up connection)"

# ------------------------------------------------------------------------------
# WORKFLOWS A, B, C: Gmail, Google Sheets, Google Drive Fixture Test Events + OAuth Guard
# ------------------------------------------------------------------------------
$providers = Invoke-Api -Method "GET" -Url "$gw/api/v1/connectors/providers" -Headers $auth
if ($providers.Count -lt 5) { throw "Expected >= 5 connector providers" }

foreach ($gp in @("GMAIL", "GOOGLE_SHEETS", "GOOGLE_DRIVE")) {
    Expect-HttpStatus -Method "GET" -Url "$gw/api/v1/connectors/oauth/$gp/authorize" -Headers $auth -ExpectedStatuses @(400) | Out-Null
}

$wfABC = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows" -Headers $auth -Body @{
    name = "Closure Workflows ABC $ts"; goal = "Fixture test for Gmail/Sheets/Drive"
    tasks = @(@{ taskKey = "dm1"; name = "Map"; taskType = "DATA_MAP"; executionOrder = 1; config = @{ mappings = @(@{ target = "ok"; source = $true; type = "BOOLEAN" }) } })
})

$fixtureResults = @()
foreach ($spec in @(
    @{ Provider = "GMAIL"; Event = "gmail.message.received"; Tag = "A"; Config = @{} },
    @{ Provider = "GOOGLE_SHEETS"; Event = "sheets.row.created"; Tag = "B"; Config = @{ spreadsheetId = "sheet-1"; worksheetName = "Sheet1" } },
    @{ Provider = "GOOGLE_DRIVE"; Event = "drive.file.created"; Tag = "C"; Config = @{} }
)) {
    $c = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/connections" -Headers $auth -Body @{
        provider = $spec.Provider; displayName = "Fixture $($spec.Provider)"; externalAccountId = "acct-$($spec.Tag)"; authType = "OAUTH2"; credentials = @{ accessToken = "fixture-token" }
    }
    $s = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/subscriptions" -Headers $auth -Body @{
        connectionId = $c.id; workflowId = $wfABC.id; eventType = $spec.Event; config = $spec.Config
    }
    $t = Invoke-Api -Method "POST" -Url "$gw/api/v1/connectors/subscriptions/$($s.id)/test" -Headers $auth -Body @{}
    if (-not $t.valid) { throw "Test payload invalid for $($spec.Provider): $($t.issues -join '; ')" }
    $execT = Unwrap-Data (Invoke-Api -Method "POST" -Url "$gw/api/v1/workflows/$($wfABC.id)/executions" -Headers $auth -Body @{ input = $t.normalizedPayload })
    $doneT = Wait-ExecutionTerminal -WfId $wfABC.id -ExecId $execT.id -AuthHeaders $auth
    if ($doneT.status -ne "COMPLETED") { throw "Workflow $($spec.Tag) failed with $($doneT.status)" }
    $fixtureResults += "$($spec.Tag):$($spec.Provider)(subId=$($s.id),testValid=$($t.valid),execId=$($execT.id),status=$($doneT.status))"
    Invoke-Api -Method "DELETE" -Url "$gw/api/v1/connectors/connections/$($c.id)" -Headers $auth | Out-Null
}
Write-Output ("[PASS] WORKFLOWS A/B/C (Fixture Test Dispatch + OAuth 400 Guard): " + ($fixtureResults -join ", "))

# ------------------------------------------------------------------------------
# FRONTEND ROUTES CHECK
# ------------------------------------------------------------------------------
foreach ($route in @("/", "/workflows", "/designer", "/schedules", "/webhooks", "/forms", "/integrations")) {
    $r = Invoke-WebRequest -Uri "$fe$route" -UseBasicParsing -TimeoutSec 10
    if ($r.StatusCode -ne 200) { throw "Frontend route $route returned $($r.StatusCode)" }
}
Write-Output "[PASS] Frontend routes /, /workflows, /designer, /schedules, /webhooks, /forms, /integrations returned HTTP 200"
Write-Output "=== ALL ROADMAP CLOSURE E2E CHECKS PASSED ==="
