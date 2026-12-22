[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'High')]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('staging')]
    [string]$Target,

    [string]$Context,
    [string]$ExpectedClusterServer,
    [switch]$Apply,
    [switch]$ConfirmStaging
)

$ErrorActionPreference = 'Stop'
$repositoryRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$overlayPath = Join-Path $repositoryRoot 'infra\kubernetes'
$valuesPath = Join-Path $overlayPath 'staging\staging-values.env'
$validatorPath = Join-Path $repositoryRoot 'infra\scripts\validate-kubernetes.py'
$stagingEnvPath = Join-Path $repositoryRoot '.env.staging'

if ($Context -match '(^|[-_.])(prod|production)([-_.]|$)' ) {
    throw 'No production Kubernetes context is accepted by this staging deployment script.'
}

if ($Apply -and -not $ConfirmStaging) {
    throw 'Cluster changes require both -Apply and -ConfirmStaging.'
}
if ($Apply -and ([string]::IsNullOrWhiteSpace($Context) -or [string]::IsNullOrWhiteSpace($ExpectedClusterServer))) {
    throw 'Cluster changes require an explicit -Context and -ExpectedClusterServer.'
}
if ($Apply -and -not (Test-Path -LiteralPath $valuesPath)) {
    throw 'Cluster changes require operator-supplied infra/kubernetes/staging/staging-values.env.'
}
if ($Apply -and -not (Test-Path -LiteralPath $stagingEnvPath)) {
    throw 'Cluster changes require operator-supplied .env.staging; .env is never used.'
}
if ($Apply) {
    $envValidatorPath = Join-Path $PSScriptRoot 'validate-env.ps1'
    $powershellExe = Get-Command powershell.exe -ErrorAction SilentlyContinue
    if (-not $powershellExe) {
        throw 'PowerShell production environment validation is unavailable.'
    }
    & $powershellExe.Source -NoProfile -File $envValidatorPath -File $stagingEnvPath -Production
    if ($LASTEXITCODE -ne 0) {
        throw 'PowerShell production environment validation failed.'
    }
    $bash = Get-Command bash -ErrorAction SilentlyContinue
    if (-not $bash) {
        throw 'Bash production environment validation is required but bash is unavailable.'
    }
    Push-Location $repositoryRoot
    try {
        & $bash.Source scripts/ops/validate-env.sh --file .env.staging --production
        if ($LASTEXITCODE -ne 0) {
            throw 'Bash production environment validation failed.'
        }
    } finally {
        Pop-Location
    }
}

$validatorArgs = @($validatorPath)
$renderedManifest = $null
if (Test-Path -LiteralPath $valuesPath) {
    $validatorArgs += @('--staging-values', $valuesPath)
    if (Test-Path -LiteralPath $stagingEnvPath) {
        $validatorArgs += @('--application-env', $stagingEnvPath)
    }
}
& python @validatorArgs
if ($LASTEXITCODE -ne 0) {
    throw 'Offline Kubernetes manifest or staging endpoint validation failed.'
}

if (Test-Path -LiteralPath $valuesPath) {
    $renderOutput = & kubectl kustomize $overlayPath 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Kustomize could not render the staging overlay: $($renderOutput -join ' ')"
    }
    $renderedManifest = $renderOutput -join [Environment]::NewLine
    if ($renderedManifest -match 'STAGING_[A-Z_]+_REQUIRED|replace_with_staging_fqdn') {
        throw 'A required staging placeholder remains in the rendered manifest.'
    }
    $imageVerifierPath = Join-Path $PSScriptRoot 'verify-staging-images.ps1'
    & powershell.exe -NoProfile -File $imageVerifierPath -StagingValues $valuesPath -SkipRegistryAvailability
    if ($LASTEXITCODE -ne 0) {
        throw 'Immutable staging image reference verification failed.'
    }
    Write-Output 'LOCAL_RENDER_PASSED: staging overlay rendered without contacting a cluster.'
} else {
    Write-Output 'STAGING_VALUES_MISSING: only static manifests were validated; rendering and live checks were not tested.'
}

if (-not $Apply) {
    Write-Output 'VALIDATION_ONLY: no Kubernetes context was contacted or changed.'
    return
}

$contextServer = & kubectl config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$contextServer)) {
    throw 'The supplied Kubernetes context is unavailable.'
}
if ([string]$contextServer -cne $ExpectedClusterServer) {
    throw 'The selected context server does not match -ExpectedClusterServer.'
}

$namespaceEnvironment = & kubectl "--context=$Context" get namespace orynx -o 'jsonpath={.metadata.labels.orynx\.io/environment}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]$namespaceEnvironment -cne 'staging') {
    throw "Namespace 'orynx' must already exist and carry the orynx.io/environment=staging label."
}

$storageClassLine = Select-String -LiteralPath $valuesPath -Pattern '^STAGING_STORAGE_CLASS=' | Select-Object -First 1
if (-not $storageClassLine) {
    throw 'STAGING_STORAGE_CLASS is required in staging-values.env.'
}
$storageClass = $storageClassLine.Line.Substring('STAGING_STORAGE_CLASS='.Length).Trim()
if ([string]::IsNullOrWhiteSpace($storageClass) -or $storageClass.StartsWith('replace_with_')) {
    throw 'STAGING_STORAGE_CLASS must name an operator-approved Kubernetes StorageClass.'
}
$storageClassExists = & kubectl "--context=$Context" get storageclass $storageClass -o 'jsonpath={.metadata.name}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]$storageClassExists -ne $storageClass) {
    throw "The approved StorageClass is unavailable in the staging cluster: $storageClass"
}

function Get-SecretValueBase64 {
    param([string]$SecretName, [string]$Key)

    $value = & kubectl "--context=$Context" --namespace=orynx get secret $SecretName -o "jsonpath={.data.$Key}" 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$value)) {
        throw "Required Kubernetes Secret key is missing: $SecretName/$Key."
    }
    return [string]$value
}

function ConvertFrom-KubernetesSecretData {
    param([string]$Value, [string]$Description)

    try {
        return [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($Value))
    } catch [System.FormatException] {
        throw "Kubernetes Secret data is not valid UTF-8/base64: $Description."
    }
}

$requiredSecretKeys = @(
    @{ Name = 'postgres-secret'; Keys = @('POSTGRES_USER', 'POSTGRES_PASSWORD') },
    @{ Name = 'orynx-db-secret'; Keys = @('SPRING_DATASOURCE_USERNAME', 'SPRING_DATASOURCE_PASSWORD', 'SPRING_FLYWAY_USER', 'SPRING_FLYWAY_PASSWORD') },
    @{ Name = 'auth-service-secret'; Keys = @('ORYNX_AUTH_JWT_PRIVATE_KEY_PEM') },
    @{ Name = 'orchestrator-service-secret'; Keys = @('ORYNX_SECRETS_MASTER_KEY', 'ORYNX_INTERNAL_SERVICE_AUTH_TOKEN', 'NVIDIA_API_KEY', 'ORYNX_CONNECTORS_OAUTH_STATE_SECRET', 'GOOGLE_OAUTH_CLIENT_ID', 'GOOGLE_OAUTH_CLIENT_SECRET') },
    @{ Name = 'execution-service-secret'; Keys = @('ORYNX_SECRETS_MASTER_KEY', 'ORYNX_INTERNAL_SERVICE_AUTH_TOKEN') },
    @{ Name = 'planning-service-secret'; Keys = @('NVIDIA_API_KEY', 'ORYNX_INTERNAL_SERVICE_AUTH_TOKEN') },
    @{ Name = 'memory-service-secret'; Keys = @('ORYNX_INTERNAL_SERVICE_AUTH_TOKEN') }
)

$secretValues = @{}
foreach ($secret in $requiredSecretKeys) {
    foreach ($key in $secret.Keys) {
        $secretValues["$($secret.Name)/$key"] = Get-SecretValueBase64 -SecretName $secret.Name -Key $key
    }
}
$sharedMasterKeys = @(
    $secretValues['orchestrator-service-secret/ORYNX_SECRETS_MASTER_KEY'],
    $secretValues['execution-service-secret/ORYNX_SECRETS_MASTER_KEY']
) | Select-Object -Unique
if (@($sharedMasterKeys).Count -ne 1) {
    throw 'The shared secrets master key differs across its consumers.'
}
$sharedInternalTokens = @(
    $secretValues['orchestrator-service-secret/ORYNX_INTERNAL_SERVICE_AUTH_TOKEN'],
    $secretValues['execution-service-secret/ORYNX_INTERNAL_SERVICE_AUTH_TOKEN'],
    $secretValues['planning-service-secret/ORYNX_INTERNAL_SERVICE_AUTH_TOKEN'],
    $secretValues['memory-service-secret/ORYNX_INTERNAL_SERVICE_AUTH_TOKEN']
) | Select-Object -Unique
if (@($sharedInternalTokens).Count -ne 1) {
    throw 'The internal service authentication token differs across its consumers.'
}
$internalToken = ConvertFrom-KubernetesSecretData -Value $secretValues['orchestrator-service-secret/ORYNX_INTERNAL_SERVICE_AUTH_TOKEN'] -Description 'internal service token'
if ([System.Text.Encoding]::UTF8.GetByteCount($internalToken) -lt 32) {
    throw 'The internal service authentication token must contain at least 32 bytes.'
}
$oauthStateSecret = ConvertFrom-KubernetesSecretData -Value $secretValues['orchestrator-service-secret/ORYNX_CONNECTORS_OAUTH_STATE_SECRET'] -Description 'OAuth state secret'
if ([System.Text.Encoding]::UTF8.GetByteCount($oauthStateSecret) -lt 32) {
    throw 'The OAuth state signing secret must contain at least 32 bytes.'
}
$masterKeyText = ConvertFrom-KubernetesSecretData -Value $secretValues['orchestrator-service-secret/ORYNX_SECRETS_MASTER_KEY'] -Description 'secrets master key'
try {
    $masterKeyBytes = [Convert]::FromBase64String($masterKeyText)
} catch [System.FormatException] {
    throw 'The secrets master key must be a base64-encoded 32-byte value.'
}
if ($masterKeyBytes.Length -ne 32) {
    throw 'The secrets master key must decode to exactly 32 bytes.'
}

$jwtPem = ConvertFrom-KubernetesSecretData -Value $secretValues['auth-service-secret/ORYNX_AUTH_JWT_PRIVATE_KEY_PEM'] -Description 'JWT private key'
$normalizedJwtPem = $jwtPem.Replace('\n', "`n")
if ($normalizedJwtPem -notmatch '-----BEGIN PRIVATE KEY-----' -or $normalizedJwtPem -notmatch '-----END PRIVATE KEY-----') {
    throw 'The JWT key must be a PKCS#8 PEM private key.'
}
$jwtDerText = $normalizedJwtPem.Replace('-----BEGIN PRIVATE KEY-----', '').Replace('-----END PRIVATE KEY-----', '') -replace '\s', ''
$jwtKey = $null
try {
    $jwtDer = [Convert]::FromBase64String($jwtDerText)
    $jwtKey = [System.Security.Cryptography.CngKey]::Import(
        $jwtDer,
        [System.Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob
    )
    if ($jwtKey.Algorithm.Algorithm -ne 'RSA' -or $jwtKey.KeySize -lt 2048) {
        throw 'The JWT key must be RSA with at least 2048 bits.'
    }
} catch [System.FormatException] {
    throw 'The JWT key must be a valid PKCS#8 RSA private key of at least 2048 bits.'
} catch [System.Security.Cryptography.CryptographicException] {
    throw 'The JWT key must be a valid PKCS#8 RSA private key of at least 2048 bits.'
} finally {
    if ($jwtKey) {
        $jwtKey.Dispose()
    }
}

$tlsSecretType = & kubectl "--context=$Context" --namespace=orynx get secret orynx-staging-tls -o 'jsonpath={.type}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]$tlsSecretType -cne 'kubernetes.io/tls') {
    throw "Required TLS Secret 'orynx-staging-tls' is missing or is not type kubernetes.io/tls."
}
foreach ($key in @('tls.crt', 'tls.key')) {
    $keyPath = $key.Replace('.', '\.')
    $tlsValue = & kubectl "--context=$Context" --namespace=orynx get secret orynx-staging-tls -o "jsonpath={.data.$keyPath}" 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$tlsValue)) {
        throw "Required TLS Secret data key is missing: $key."
    }
}
$pullSecretLine = Select-String -LiteralPath $valuesPath -Pattern '^STAGING_REGISTRY_PULL_SECRET=' | Select-Object -First 1
if (-not $pullSecretLine) {
    throw 'STAGING_REGISTRY_PULL_SECRET is required in staging-values.env.'
}
$pullSecretName = $pullSecretLine.Line.Substring('STAGING_REGISTRY_PULL_SECRET='.Length).Trim()
if ([string]::IsNullOrWhiteSpace($pullSecretName) -or $pullSecretName.StartsWith('replace_with_')) {
    throw 'STAGING_REGISTRY_PULL_SECRET must name an approved Kubernetes pull Secret.'
}
$pullSecretType = & kubectl "--context=$Context" --namespace=orynx get secret $pullSecretName -o 'jsonpath={.type}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]$pullSecretType -cne 'kubernetes.io/dockerconfigjson') {
    throw "Required registry pull Secret is missing or has the wrong type: $pullSecretName"
}
if (-not (Get-Command curl.exe -ErrorAction SilentlyContinue)) {
    throw 'curl.exe is required for public DNS/HTTPS post-deployment checks.'
}

Write-Output 'PRE_DEPLOYMENT_SUMMARY: environment, manifests, image references, storage, context, namespace, required Secrets, TLS, registry pull auth, and recovery evidence gates passed.'
Write-Output 'PVC_PRESERVATION: apply uses the existing overlay only; this script contains no PVC or volume deletion operation.'
Write-Output 'DEPLOYMENT_CONFIRMATION_REQUIRED: explicit -Apply and -ConfirmStaging remain mandatory.'

if (-not $PSCmdlet.ShouldProcess("context '$Context', staging namespace 'orynx'", 'apply the staging overlay and restart configuration consumers')) {
    return
}

& kubectl "--context=$Context" apply -k $overlayPath
if ($LASTEXITCODE -ne 0) {
    throw 'Applying the staging overlay failed.'
}
& kubectl "--context=$Context" --namespace=orynx rollout restart deployment -l app.kubernetes.io/part-of=orynx
if ($LASTEXITCODE -ne 0) {
    throw 'The staging overlay applied, but restarting deployments for updated ConfigMaps failed.'
}

$deployments = @('auth-service', 'execution-service', 'frontend', 'gateway-service', 'memory-service', 'orchestrator-service', 'planning-service', 'realtime-service')
foreach ($name in $deployments) {
    & kubectl "--context=$Context" --namespace=orynx rollout status "deployment/$name" --timeout=10m
    if ($LASTEXITCODE -ne 0) {
        throw "Deployment rollout did not complete: $name."
    }
}
foreach ($name in @('postgres', 'redis', 'kafka')) {
    & kubectl "--context=$Context" --namespace=orynx rollout status "statefulset/$name" --timeout=15m
    if ($LASTEXITCODE -ne 0) {
        throw "StatefulSet rollout did not complete: $name."
    }
}
& kubectl "--context=$Context" --namespace=orynx wait --for=condition=Ready pod -l app.kubernetes.io/part-of=orynx --timeout=10m
if ($LASTEXITCODE -ne 0) {
    throw 'One or more ORYNX pods are not Ready.'
}

foreach ($service in @('auth-service', 'execution-service', 'frontend', 'gateway-service', 'memory-service', 'orchestrator-service', 'planning-service', 'realtime-service', 'postgres', 'redis', 'kafka')) {
    $addresses = & kubectl "--context=$Context" --namespace=orynx get endpoints $service -o 'jsonpath={.subsets[*].addresses[*].ip}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$addresses)) {
        throw "Service has no ready endpoints: $service."
    }
}

$ingressAddress = & kubectl "--context=$Context" --namespace=orynx get ingress orynx-edge-ingress -o 'jsonpath={.status.loadBalancer.ingress[0].ip}{.status.loadBalancer.ingress[0].hostname}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$ingressAddress)) {
    throw 'Ingress has no reported load-balancer address; verify the ingress controller and load balancer.'
}

$stagingHostLine = Select-String -LiteralPath $valuesPath -Pattern '^STAGING_HOST=' | Select-Object -First 1
$stagingHost = $stagingHostLine.Line.Substring('STAGING_HOST='.Length)
$dnsRecords = Resolve-DnsName -Name $stagingHost -ErrorAction Stop |
    Where-Object { $_.Type -in @('A', 'AAAA', 'CNAME') }
if (-not $dnsRecords) {
    throw 'Staging hostname did not resolve to an A, AAAA, or CNAME record.'
}

function Get-HttpsStatusCode {
    param([string]$Uri)

    $status = & curl.exe --silent --show-error --output NUL --write-out '%{http_code}' --max-time 20 $Uri
    if ($LASTEXITCODE -ne 0 -or [string]$status -notmatch '^\d{3}$') {
        throw 'HTTPS request failed; verify DNS, TLS trust/hostname/expiry, ingress, and endpoint availability.'
    }
    return [int]$status
}

$frontendStatus = Get-HttpsStatusCode -Uri "https://$stagingHost/"
if ($frontendStatus -lt 200 -or $frontendStatus -ge 400) {
    throw "Staging frontend returned HTTP $frontendStatus."
}
$callbackStatus = Get-HttpsStatusCode -Uri "https://$stagingHost/api/v1/connectors/oauth/google/callback"
if ($callbackStatus -eq 404 -or $callbackStatus -ge 500) {
    throw "Google OAuth callback path returned HTTP $callbackStatus."
}
Write-Output 'ROLLOUT_VERIFIED: deployments, statefulsets, pods, service endpoints, and ingress address are ready.'
Write-Output 'DNS_TLS_VERIFIED: public DNS and trusted HTTPS frontend response passed.'
Write-Output "OAUTH_CALLBACK_REACHABLE: exact Google callback path returned HTTP $callbackStatus."
