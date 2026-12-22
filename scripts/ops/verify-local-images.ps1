<#
.SYNOPSIS
  Validates that all eight locally built ORYNX application images match the
  docker-desktop Kustomize overlay and are available to the local runtime.
.DESCRIPTION
  Read-only. Never pulls from or pushes to an external registry.
#>
[CmdletBinding()]
param(
    [string]$OverlayPath,
    [string]$Context = "docker-desktop",
    [string]$ExpectedClusterServer = "https://127.0.0.1:6443",
    [switch]$SkipRuntimeCheck
)

$ErrorActionPreference = "Stop"

function Fail([string]$message) {
    throw $message
}

if ($Context -match '(^|[-_.])(prod|production)([-_.]|$)' -or $Context -cne "docker-desktop") {
    Fail "Only the 'docker-desktop' Kubernetes context is accepted by this local image validator."
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($OverlayPath)) {
    $OverlayPath = Join-Path $repoRoot "infra\kubernetes\overlays\docker-desktop"
}
if (-not (Test-Path -LiteralPath $OverlayPath -PathType Container)) {
    Fail "Overlay directory not found: $OverlayPath"
}

$kubectl = Get-Command kubectl -ErrorAction SilentlyContinue
if (-not $kubectl) {
    Fail "kubectl is required to render the docker-desktop overlay."
}
$docker = Get-Command docker -ErrorAction SilentlyContinue
if (-not $docker) {
    Fail "docker CLI is required to verify local image availability."
}

$expectedServices = @(
    "auth-service",
    "execution-service",
    "frontend",
    "gateway-service",
    "memory-service",
    "orchestrator-service",
    "planning-service",
    "realtime-service"
)

$renderedLines = & $kubectl.Source kustomize --load-restrictor=LoadRestrictionsNone $OverlayPath 2>&1
if ($LASTEXITCODE -ne 0) {
    Fail "Kustomize failed to render overlay: $($renderedLines -join ' ')"
}

# Parse Deployment container image and imagePullPolicy from rendered YAML.
$currentKind = ""
$currentName = ""
$inContainers = $false
$foundImages = @{}
$foundPolicies = @{}
$pullSecretCount = 0

foreach ($raw in $renderedLines) {
    $line = [string]$raw
    if ($line -eq "---") {
        $currentKind = ""
        $currentName = ""
        $inContainers = $false
        continue
    }
    if ($line -match '^kind:\s*(\S+)\s*$') {
        $currentKind = $Matches[1]
        continue
    }
    if ($currentKind -eq "Deployment" -and [string]::IsNullOrWhiteSpace($currentName) -and $line -match '^  name:\s*(\S+)\s*$') {
        $currentName = $Matches[1]
        continue
    }
    if ($currentKind -eq "Deployment") {
        if ($line -match '^\s+imagePullSecrets:\s*') {
            $pullSecretCount++
        }
        if ($line -match '^\s+containers:\s*$') {
            $inContainers = $true
            continue
        }
        if ($inContainers -and $line -match '^\s+(?:-\s+)?image:\s*(\S+)\s*$') {
            $foundImages[$currentName] = $Matches[1]
            continue
        }
        if ($inContainers -and $line -match '^\s+(?:-\s+)?imagePullPolicy:\s*(\S+)\s*$') {
            $foundPolicies[$currentName] = $Matches[1]
            continue
        }
    }
}

if ($pullSecretCount -gt 0) {
    Fail "Rendered docker-desktop overlay must not reference imagePullSecrets."
}

foreach ($svc in $expectedServices) {
    if (-not $foundImages.ContainsKey($svc)) {
        Fail "Missing rendered Deployment image for service: $svc"
    }
    $img = [string]$foundImages[$svc]
    $expectedRepo = "orynx-$svc"
    if ($img -match ':latest$') {
        Fail "Mutable :latest tag rejected for $svc ($img). Use a verified local @sha256 digest."
    }
    if ($img -notmatch "^$([regex]::Escape($expectedRepo))@sha256:[0-9a-f]{64}$") {
        Fail "Invalid local immutable image reference for $svc`: $img"
    }
    if (-not $foundPolicies.ContainsKey($svc) -or $foundPolicies[$svc] -cne "Never") {
        Fail "Deployment $svc must set imagePullPolicy: Never in docker-desktop overlay."
    }

    $inspectOut = & $docker.Source image inspect $img --format '{{.Id}}|{{json .RepoDigests}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$inspectOut)) {
        Fail "Local image not found in Docker Desktop daemon for $svc`: $img"
    }
    $parts = ([string]$inspectOut).Trim().Split('|', 2)
    $expectedId = "sha256:" + ($img -split '@sha256:', 2)[1]
    if ($parts[0] -cne $expectedId) {
        Fail "Local image ID mismatch for $svc (expected $expectedId, got $($parts[0]))."
    }
    Write-Output "LOCAL_IMAGE_VERIFIED: $svc -> $img"
}

if (-not $SkipRuntimeCheck) {
    $contextServer = (& $kubectl.Source config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $contextServer -cne $ExpectedClusterServer) {
        Fail "Context '$Context' server '$contextServer' does not match expected local API server '$ExpectedClusterServer'."
    }
    $runtime = (& $kubectl.Source "--context=$Context" get nodes -o 'jsonpath={.items[0].status.nodeInfo.containerRuntimeVersion}' 2>$null | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($runtime)) {
        Fail "Could not query Kubernetes node containerRuntimeVersion on context '$Context'."
    }
    if ($runtime -notmatch '^docker://') {
        Fail "Expected Docker Desktop shared docker:// runtime so local daemon images are directly visible; got '$runtime'."
    }
    Write-Output "K8S_RUNTIME_VERIFIED: $Context ($ExpectedClusterServer) runtime=$runtime"
}

Write-Output "ALL_LOCAL_IMAGES_VERIFIED: 8/8 application images match overlay digests and use imagePullPolicy=Never."
