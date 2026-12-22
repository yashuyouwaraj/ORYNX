<#
.SYNOPSIS
  Safely validates eight immutable staging image references.
.DESCRIPTION
  Read-only: parses staging values, verifies SHA-256 references, optionally
  checks registry availability through Docker, and optionally verifies pull
  Secret references against a supplied staging Kubernetes context.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$StagingValues,

    [string]$Context,
    [string]$ExpectedClusterServer,
    [string]$Namespace = "orynx",
    [string]$RegistryPullSecretName,
    [switch]$SkipRegistryAvailability,
    [switch]$VerifyArchitecture
)

$ErrorActionPreference = "Stop"

function Fail([string]$message) {
    throw $message
}

if (-not (Test-Path -LiteralPath $StagingValues -PathType Leaf)) {
    Fail "Staging values file not found: $StagingValues"
}

$serviceKeys = [ordered]@{
    STAGING_IMAGE_AUTH_SERVICE = "auth-service"
    STAGING_IMAGE_EXECUTION_SERVICE = "execution-service"
    STAGING_IMAGE_FRONTEND = "frontend"
    STAGING_IMAGE_GATEWAY_SERVICE = "gateway-service"
    STAGING_IMAGE_MEMORY_SERVICE = "memory-service"
    STAGING_IMAGE_ORCHESTRATOR_SERVICE = "orchestrator-service"
    STAGING_IMAGE_PLANNING_SERVICE = "planning-service"
    STAGING_IMAGE_REALTIME_SERVICE = "realtime-service"
}
$values = @{}
foreach ($rawLine in Get-Content -LiteralPath $StagingValues) {
    $line = $rawLine.TrimEnd("`r")
    if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith("#")) {
        continue
    }
    $index = $line.IndexOf("=")
    if ($index -gt 0) {
        $values[$line.Substring(0, $index).Trim()] = $line.Substring($index + 1).Trim()
    }
}

$docker = Get-Command docker -ErrorAction SilentlyContinue
if (-not $SkipRegistryAvailability -and -not $docker) {
    Fail "Docker CLI is required for registry availability checks; use -SkipRegistryAvailability only if registry access is separately verified."
}

foreach ($entry in $serviceKeys.GetEnumerator()) {
    if (-not $values.ContainsKey($entry.Key) -or [string]::IsNullOrWhiteSpace([string]$values[$entry.Key])) {
        Fail "Missing required setting: $($entry.Key)"
    }
    $image = [string]$values[$entry.Key]
    if ($image -match 'replace_with_|@sha256:[^a-fA-F0-9]' -or
        $image -notmatch '@sha256:[0-9a-f]{64}$') {
        Fail "Invalid immutable image reference for $($entry.Value): $($entry.Key)"
    }
    $imageName = $image.Split("@")[0]
    if (-not $imageName.EndsWith("/orynx/$($entry.Value)", [StringComparison]::OrdinalIgnoreCase)) {
        Fail "Image repository mismatch for $($entry.Value): $($entry.Key)"
    }

    if (-not $SkipRegistryAvailability) {
        & $docker.Source manifest inspect $image *> $null
        if ($LASTEXITCODE -ne 0) {
            Fail "Registry could not provide image for $($entry.Key); verify registry access and availability."
        }
        Write-Output "IMAGE_AVAILABLE: $($entry.Value)"

        if ($VerifyArchitecture) {
            $manifest = & $docker.Source manifest inspect $image 2>$null
            if ($LASTEXITCODE -ne 0) {
                Fail "Architecture check failed for $($entry.Key)."
            }
            $manifestText = $manifest -join "`n"
            if ($manifestText -notmatch 'amd64|arm64') {
                Fail "No recognized amd64 or arm64 architecture metadata for $($entry.Key)."
            }
            Write-Output "ARCHITECTURE_METADATA_FOUND: $($entry.Value)"
        }
    }
}

if (-not [string]::IsNullOrWhiteSpace($Context)) {
    if ([string]::IsNullOrWhiteSpace($ExpectedClusterServer)) {
        Fail "-ExpectedClusterServer is required with -Context."
    }
    $kubectl = Get-Command kubectl -ErrorAction SilentlyContinue
    if (-not $kubectl) {
        Fail "kubectl is required for pull-Secret verification."
    }
    $contextServer = & $kubectl.Source config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]$contextServer -cne $ExpectedClusterServer) {
        Fail "The selected Kubernetes context does not match the expected staging API server."
    }
    $namespaceEnvironment = & $kubectl.Source "--context=$Context" get namespace $Namespace -o 'jsonpath={.metadata.labels.orynx\.io/environment}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]$namespaceEnvironment -cne "staging") {
        Fail "The namespace is not the approved staging namespace."
    }
    if (-not [string]::IsNullOrWhiteSpace($RegistryPullSecretName)) {
        $secretType = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $RegistryPullSecretName -o 'jsonpath={.type}' 2>$null
        if ($LASTEXITCODE -ne 0 -or [string]$secretType -cne "kubernetes.io/dockerconfigjson") {
            Fail "Registry pull Secret is missing or has the wrong type."
        }
    }
    foreach ($service in $serviceKeys.Values) {
        $pullSecrets = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get deployment $service -o 'jsonpath={.spec.template.spec.imagePullSecrets[*].name}' 2>$null
        if ($LASTEXITCODE -ne 0) {
            Fail "Could not inspect deployment imagePullSecrets: $service"
        }
        if (-not [string]::IsNullOrWhiteSpace($RegistryPullSecretName) -and
            $pullSecrets -notmatch "(^|\\s)$([regex]::Escape($RegistryPullSecretName))($|\\s)") {
            Fail "Deployment $service does not reference registry pull Secret '$RegistryPullSecretName'."
        }
    }
}

Write-Output "IMMUTABLE_IMAGE_REFERENCES_VERIFIED: eight application services."
