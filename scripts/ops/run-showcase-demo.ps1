<#
.SYNOPSIS
    OrynX Deterministic End-to-End Showcase Smoke Script.
.DESCRIPTION
    Exercises the core OrynX platform path through gateway-service without external AI keys:
      1. Gateway health check (200) and unauthenticated observability fail-closed check (401)
      2. Ephemeral user registration & RS256 JWT login
      3. 4-task diamond DAG creation, start, and completion polling
      4. Task status verification (4/4 COMPLETED) and execution timeline verification
      5. Authenticated observability overview check with W3C traceparent propagation
#>
param(
    [string]$BaseUrl = "http://localhost:8080",
    [string]$Email = "",
    [string]$Password = "",
    [int]$TimeoutSeconds = 60
)

$ErrorActionPreference = "Stop"
$BaseUrl = $BaseUrl.TrimEnd("/")

function Pass([string]$msg) { Write-Output "[PASS] $msg" }
function Fail([string]$msg) { Write-Error "[FAIL] $msg"; exit 1 }

function New-RandomPassword {
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $bytes = New-Object byte[] 16
    $rng.GetBytes($bytes)
    $hex = ($bytes | ForEach-Object { $_.ToString("x2") }) -join ""
    return "Orx!9aZ_$hex"
}

function New-TraceContext {
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $traceBytes = New-Object byte[] 16
    $spanBytes = New-Object byte[] 8
    $rng.GetBytes($traceBytes)
    $rng.GetBytes($spanBytes)
    $traceId = ($traceBytes | ForEach-Object { $_.ToString("x2") }) -join ""
    $spanId = ($spanBytes | ForEach-Object { $_.ToString("x2") }) -join ""
    return @{
        traceId = $traceId
        traceparent = "00-$traceId-$spanId-01"
        correlationId = [guid]::NewGuid().ToString()
    }
}

function Get-HttpStatus([string]$Url, [hashtable]$Headers = @{}) {
    try {
        $resp = Invoke-WebRequest -Uri $Url -Method Get -Headers $Headers -UseBasicParsing -TimeoutSec 25
        return [int]$resp.StatusCode
    } catch [System.Net.WebException] {
        if ($_.Exception.Response -ne $null) {
            return [int]$_.Exception.Response.StatusCode
        }
        throw
    }
}

# 1. Gateway health & fail-closed unauthenticated observability check
$healthStatus = Get-HttpStatus "$BaseUrl/actuator/health"
if ($healthStatus -ne 200) { Fail "Gateway /actuator/health returned $healthStatus (expected 200)" }
Pass "Gateway /actuator/health -> 200"

$unauthStatus = Get-HttpStatus "$BaseUrl/api/v1/observability/overview"
if ($unauthStatus -ne 401) { Fail "Unauthenticated /api/v1/observability/overview returned $unauthStatus (expected 401)" }
Pass "Unauthenticated /api/v1/observability/overview -> 401"

# 2. Ephemeral registration & login
if ([string]::IsNullOrWhiteSpace($Email)) {
    $Email = "showcase-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())@orynx.local"
}
if ([string]::IsNullOrWhiteSpace($Password)) {
    $Password = New-RandomPassword
}

$authPayload = @{ email = $Email; password = $Password } | ConvertTo-Json -Compress
$trace = New-TraceContext
$baseHeaders = @{
    "Content-Type"     = "application/json"
    "traceparent"      = $trace.traceparent
    "X-Correlation-ID" = $trace.correlationId
    "X-Request-ID"     = $trace.correlationId
}

$null = Invoke-RestMethod -Uri "$BaseUrl/api/v1/users/register" -Method Post -Headers $baseHeaders -Body $authPayload -TimeoutSec 25
Pass "Registered ephemeral showcase user ($Email)"

$loginResp = Invoke-RestMethod -Uri "$BaseUrl/api/v1/users/login" -Method Post -Headers $baseHeaders -Body $authPayload -TimeoutSec 25
$token = if ($loginResp.PSObject.Properties["data"] -and $loginResp.data) { [string]$loginResp.data } else { [string]$loginResp }
if ([string]::IsNullOrWhiteSpace($token)) { Fail "Login succeeded but returned an empty JWT token" }
Pass "Authenticated via /api/v1/users/login (RS256 JWT acquired)"

$authHeaders = @{
    "Authorization"    = "Bearer $token"
    "Content-Type"     = "application/json"
    "traceparent"      = $trace.traceparent
    "X-Correlation-ID" = $trace.correlationId
    "X-Request-ID"     = $trace.correlationId
}

# 3. Create 4-task diamond DAG and start execution
$wfPayload = @{
    name  = "Showcase Diamond DAG"
    goal  = "Verify end-to-end orchestration, execution, timeline, and observability"
    tasks = @(
        @{
            taskKey   = "init"
            name      = "Initialize"
            taskType  = "NOOP"
            dependsOn = @()
        },
        @{
            taskKey   = "branch-a"
            name      = "Echo Branch"
            taskType  = "ECHO"
            dependsOn = @("init")
            config    = @{ message = "orynx-showcase-branch-a" }
        },
        @{
            taskKey   = "branch-b"
            name      = "Transform Branch"
            taskType  = "TRANSFORM"
            dependsOn = @("init")
            config    = @{ operation = "UPPERCASE"; value = "orynx" }
        },
        @{
            taskKey   = "join"
            name      = "Finalize Join"
            taskType  = "NOOP"
            dependsOn = @("branch-a", "branch-b")
        }
    )
} | ConvertTo-Json -Depth 6 -Compress

$created = Invoke-RestMethod -Uri "$BaseUrl/api/v1/workflows" -Method Post -Headers $authHeaders -Body $wfPayload -TimeoutSec 25
$wfId = $created.id
if (-not $wfId) { Fail "Workflow creation did not return an id" }
Pass "Created 4-task diamond DAG workflow (id=$wfId)"

$null = Invoke-RestMethod -Uri "$BaseUrl/api/v1/workflows/$wfId/start" -Method Patch -Headers $authHeaders -TimeoutSec 25
Pass "Started workflow $wfId"

$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$finalStatus = "UNKNOWN"
while ((Get-Date) -lt $deadline) {
    $wf = Invoke-RestMethod -Uri "$BaseUrl/api/v1/workflows/$wfId" -Method Get -Headers $authHeaders -TimeoutSec 25
    $finalStatus = [string]$wf.status
    if ($finalStatus -eq "COMPLETED") { break }
    if ($finalStatus -in @("FAILED", "CANCELLED")) {
        Fail "Workflow $wfId ended in unexpected terminal status: $finalStatus"
    }
    Start-Sleep -Seconds 1
}
if ($finalStatus -ne "COMPLETED") {
    Fail "Workflow $wfId did not complete within ${TimeoutSeconds}s (last status: $finalStatus)"
}
Pass "Workflow $wfId completed (status=COMPLETED)"

# 4. Verify all 4 tasks completed and timeline recorded events
$tasksResp = Invoke-RestMethod -Uri "$BaseUrl/api/v1/workflows/$wfId/tasks?page=0&size=20" -Method Get -Headers $authHeaders -TimeoutSec 25
$tasks = if ($tasksResp.PSObject.Properties["content"]) { @($tasksResp.content) } else { @($tasksResp) }
$completedCount = @($tasks | Where-Object { $_.status -eq "COMPLETED" }).Count
if ($tasks.Count -ne 4 -or $completedCount -ne 4) {
    Fail "Expected 4/4 COMPLETED tasks for workflow $wfId, observed $completedCount/$($tasks.Count)"
}
Pass "Verified 4/4 tasks COMPLETED for workflow $wfId"

$timelineResp = Invoke-RestMethod -Uri "$BaseUrl/api/v1/timeline/$wfId`?page=0&size=50" -Method Get -Headers $authHeaders -TimeoutSec 25
$events = if ($timelineResp.PSObject.Properties["content"]) { @($timelineResp.content) } else { @($timelineResp) }
if ($events.Count -lt 1) {
    Fail "Expected execution timeline events for workflow $wfId, observed 0"
}
Pass "Verified execution timeline ($($events.Count) events)"

# 5. Authenticated observability overview with traceparent
$obsStatus = Get-HttpStatus "$BaseUrl/api/v1/observability/overview" $authHeaders
if ($obsStatus -ne 200) { Fail "Authenticated /api/v1/observability/overview returned $obsStatus (expected 200)" }
Pass "Authenticated /api/v1/observability/overview -> 200 (traceId=$($trace.traceId))"

Write-Output ""
Write-Output "SHOWCASE DEMO PASSED: workflowId=$wfId, tasks=4/4 COMPLETED, timelineEvents=$($events.Count), traceId=$($trace.traceId)"
