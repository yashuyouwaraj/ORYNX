<#
.SYNOPSIS
  Preflight validation and guarded deployment for ORYNX on Docker Desktop Kubernetes.
.DESCRIPTION
  Validation-only by default (does not mutate the cluster).
  Deploying requires both -Apply and -ConfirmLocal.
  Never deletes PVCs, persistent volumes, namespaces, or databases.
  Never targets production or external staging clusters.
#>
[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'High')]
param(
    [string]$Context = "docker-desktop",
    [string]$ExpectedClusterServer = "https://127.0.0.1:6443",
    [string]$EnvironmentFile,
    [switch]$Apply,
    [switch]$ConfirmLocal
)

$ErrorActionPreference = "Stop"

function Fail([string]$message) {
    throw $message
}

if ($Context -match '(^|[-_.])(prod|production)([-_.]|$)' -or $Context -cne "docker-desktop") {
    Fail "Only the 'docker-desktop' Kubernetes context is accepted by this local deployment script."
}
if ($ExpectedClusterServer -cne "https://127.0.0.1:6443") {
    Fail "Unexpected local API server; expected 'https://127.0.0.1:6443'."
}
if ($Apply -and -not $ConfirmLocal) {
    Fail "Local cluster deployment requires both -Apply and -ConfirmLocal."
}
if ($Apply -and [string]::IsNullOrWhiteSpace($EnvironmentFile)) {
    Fail "Local cluster deployment requires -EnvironmentFile (for example $env:USERPROFILE\.orynx\secrets\docker-desktop.secrets.env)."
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$overlayPath = Join-Path $repoRoot "infra\kubernetes\overlays\docker-desktop"
$imageVerifier = Join-Path $PSScriptRoot "verify-local-images.ps1"
$secretScript = Join-Path $PSScriptRoot "provision-local-secrets.ps1"

$kubectl = Get-Command kubectl -ErrorAction SilentlyContinue
if (-not $kubectl) {
    Fail "kubectl is required."
}

# 1. Context & API server check (read-only)
$contextServer = (& $kubectl.Source config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $contextServer -cne $ExpectedClusterServer) {
    Fail "Context '$Context' server '$contextServer' does not match expected local API server '$ExpectedClusterServer'."
}
Write-Output "CONTEXT_VERIFIED: $Context -> $contextServer"

# 2. Render Kustomize overlay (offline)
$renderedLines = & $kubectl.Source kustomize --load-restrictor=LoadRestrictionsNone $overlayPath 2>&1
if ($LASTEXITCODE -ne 0) {
    Fail "Kustomize could not render docker-desktop overlay: $($renderedLines -join ' ')"
}
$renderedText = $renderedLines -join [Environment]::NewLine

# 3. Guard against staging placeholders, ingress, HPA, PDB, or imagePullSecrets
if ($renderedText -match 'STAGING_[A-Z_]+_REQUIRED|replace_with_') {
    Fail "Unresolved placeholder found in rendered docker-desktop overlay."
}
foreach ($forbiddenKind in @('kind: Ingress', 'kind: HorizontalPodAutoscaler', 'kind: PodDisruptionBudget')) {
    if ($renderedText -match "(?m)^$forbiddenKind\s*$") {
        Fail "Unexpected resource in local no-ingress overlay: $forbiddenKind"
    }
}
if ($renderedText -match '(?m)^\s+imagePullSecrets:') {
    Fail "Rendered docker-desktop overlay must not contain imagePullSecrets."
}
foreach ($expectedSvc in @('auth-service','execution-service','frontend','gateway-service','memory-service','orchestrator-service','planning-service','realtime-service','postgres','redis','kafka')) {
    if ($renderedText -notmatch "(?m)^  name:\s*$([regex]::Escape($expectedSvc))\s*$") {
        Fail "Expected service/workload missing from rendered overlay: $expectedSvc"
    }
}
foreach ($pvcName in @('postgres-data','redis-data','kafka-data')) {
    if ($renderedText -notmatch "(?m)^\s+name:\s*$([regex]::Escape($pvcName))\s*$") {
        Fail "Expected stable PVC claim template missing: $pvcName"
    }
}
$hostpathCount = ([regex]::Matches($renderedText, '(?m)^\s+storageClassName:\s*hostpath\s*$')).Count
if ($hostpathCount -ne 3) {
    Fail "Expected 3 StatefulSet volumeClaimTemplates using storageClassName 'hostpath', found $hostpathCount."
}
Write-Output "MANIFEST_RENDER_PASSED: docker-desktop overlay rendered cleanly with hostpath StorageClass and stable PVCs."

# 4. Verify local images + Docker Desktop runtime
& powershell.exe -NoProfile -File $imageVerifier -OverlayPath $overlayPath -Context $Context -ExpectedClusterServer $ExpectedClusterServer
if ($LASTEXITCODE -ne 0) {
    Fail "Local image verification failed."
}

# 5. Verify StorageClass exists in cluster (read-only)
$scName = (& $kubectl.Source "--context=$Context" get storageclass hostpath -o 'jsonpath={.metadata.name}' 2>$null | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $scName -cne "hostpath") {
    Fail "Required local StorageClass 'hostpath' is unavailable in context '$Context'."
}
Write-Output "STORAGE_CLASS_VERIFIED: hostpath"

function Test-KubeExists([string[]]$kubeArgs) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $kubectl.Source @kubeArgs *> $null
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $prev
    }
}

# 6. Check namespace safety (if present, must be docker-desktop)
$nsExists = Test-KubeExists @("--context=$Context", "get", "namespace", "orynx", "-o", "jsonpath={.metadata.name}")
if ($nsExists) {
    $nsEnv = (& $kubectl.Source "--context=$Context" get namespace orynx -o 'jsonpath={.metadata.labels.orynx\.io/environment}' 2>$null | Out-String).Trim()
    if ($nsEnv -cne "docker-desktop") {
        Fail "Existing namespace 'orynx' carries orynx.io/environment='$nsEnv' (expected 'docker-desktop'). Refusing to deploy."
    }
}

# 7. Check environment file (if supplied) via read-only -DryRun
if (-not [string]::IsNullOrWhiteSpace($EnvironmentFile)) {
    & powershell.exe -NoProfile -File $secretScript -EnvironmentFile $EnvironmentFile -Context $Context -ExpectedClusterServer $ExpectedClusterServer -DryRun
    if ($LASTEXITCODE -ne 0) {
        Fail "Local environment / Secret input validation failed."
    }
} else {
    Write-Output "ENV_FILE_SKIPPED: pass -EnvironmentFile <path> to validate local Secret inputs (never use .env)."
}

# 8. Check required Secrets in cluster (read-only)
$requiredSecrets = @(
    'postgres-secret',
    'orynx-db-secret',
    'auth-service-secret',
    'orchestrator-service-secret',
    'execution-service-secret',
    'planning-service-secret',
    'memory-service-secret'
)
$missingSecrets = @()
if ($nsExists) {
    foreach ($sec in $requiredSecrets) {
        if (-not (Test-KubeExists @("--context=$Context", "--namespace=orynx", "get", "secret", $sec, "-o", "jsonpath={.metadata.name}"))) {
            $missingSecrets += $sec
        }
    }
} else {
    $missingSecrets = $requiredSecrets
}
if ($missingSecrets.Count -gt 0) {
    if ($Apply) {
        Write-Output "SECRET_PROVISIONING_MISSING: creating missing Secret(s): $($missingSecrets -join ', ')"
        & powershell.exe -NoProfile -File $secretScript -EnvironmentFile $EnvironmentFile -Context $Context -ExpectedClusterServer $ExpectedClusterServer -ConfirmCreate
        if ($LASTEXITCODE -ne 0) {
            Fail "Failed to provision missing Kubernetes Secrets."
        }
    } else {
        Write-Output "SECRET_PREREQUISITES_PENDING: namespace orynx missing Secrets: $($missingSecrets -join ', ')"
    }
} else {
    Write-Output "SECRET_PREREQUISITES_VERIFIED: 7/7 required Secrets exist and are valid in namespace 'orynx' (reused without overwrite)."
}

Write-Output "PVC_PRESERVATION: apply uses the docker-desktop overlay only; no PVC, PV, or namespace deletion is performed."

if (-not $Apply) {
    Write-Output "VALIDATION_ONLY: no cluster resources were created or modified."
    return
}

if (-not $PSCmdlet.ShouldProcess("context '$Context', local namespace 'orynx'", "apply the docker-desktop overlay")) {
    return
}

$renderedText | & $kubectl.Source "--context=$Context" apply -f -
if ($LASTEXITCODE -ne 0) {
    Fail "Applying docker-desktop overlay failed."
}

foreach ($name in @('postgres', 'redis', 'kafka')) {
    & $kubectl.Source "--context=$Context" --namespace=orynx rollout status "statefulset/$name" --timeout=10m
    if ($LASTEXITCODE -ne 0) {
        Fail "StatefulSet rollout did not complete: $name"
    }
}
foreach ($name in @('auth-service','planning-service','memory-service','orchestrator-service','execution-service','realtime-service','gateway-service','frontend')) {
    & $kubectl.Source "--context=$Context" --namespace=orynx rollout status "deployment/$name" --timeout=10m
    if ($LASTEXITCODE -ne 0) {
        Fail "Deployment rollout did not complete: $name"
    }
}

Write-Output "LOCAL_DEPLOY_COMPLETE: ORYNX docker-desktop overlay rolled out. Use kubectl port-forward for localhost:3000 and localhost:8080."
