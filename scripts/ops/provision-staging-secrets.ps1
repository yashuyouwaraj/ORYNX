<#
.SYNOPSIS
  Validation-first staging Kubernetes Secret provisioning.
.DESCRIPTION
  Creates no resources unless -ConfirmCreate is supplied. -DryRun is read-only.
  Never writes Secret YAML or prints Secret values.
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("staging")]
    [string]$Target,

    [Parameter(Mandatory = $true)]
    [string]$Context,

    [Parameter(Mandatory = $true)]
    [string]$ExpectedClusterServer,

    [Parameter(Mandatory = $true)]
    [ValidateSet("orynx")]
    [string]$Namespace,

    [Parameter(Mandatory = $true)]
    [string]$EnvironmentFile,

    [string]$TLSCertFile,
    [string]$TLSKeyFile,
    [string]$RegistryPullSecretName = "orynx-registry-pull",

    [switch]$DryRun,
    [switch]$ConfirmCreate,
    [switch]$ConfirmOverwrite
)

$ErrorActionPreference = "Stop"

function Fail([string]$message) {
    throw $message
}

function Test-Placeholder([string]$value) {
    return [string]::IsNullOrWhiteSpace($value) -or $value.StartsWith("replace_with_", [StringComparison]::OrdinalIgnoreCase)
}

function Read-EnvironmentFile([string]$path) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        Fail "Environment file not found: $path"
    }
    $values = @{}
    foreach ($rawLine in Get-Content -LiteralPath $path) {
        $line = $rawLine.TrimEnd("`r")
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith("#")) {
            continue
        }
        $index = $line.IndexOf("=")
        if ($index -le 0) {
            continue
        }
        $key = $line.Substring(0, $index).Trim()
        $value = $line.Substring($index + 1).Trim()
        if ($value.Length -ge 2 -and
            (($value.StartsWith('"') -and $value.EndsWith('"')) -or
             ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        $values[$key] = $value
    }
    return $values
}

function Get-RequiredValue($values, [string]$key) {
    if (-not $values.ContainsKey($key) -or (Test-Placeholder ([string]$values[$key]))) {
        Fail "Missing or placeholder required environment variable: $key"
    }
    return [string]$values[$key]
}

function Test-Pkcs8RsaPrivateKey([string]$pem) {
    $openssl = Get-Command openssl -ErrorAction SilentlyContinue
    if (-not $openssl) {
        Fail "OpenSSL is required to validate and provision the JWT RSA private key."
    }
    $normalized = $pem.Replace('\n', "`n")
    if ($normalized -notmatch '-----BEGIN PRIVATE KEY-----' -or $normalized -notmatch '-----END PRIVATE KEY-----') {
        Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must be a PKCS#8 private key."
    }
    $tempFile = Join-Path ([System.IO.Path]::GetTempPath()) ("orynx-jwt-" + [Guid]::NewGuid().ToString("N") + ".pem")
    try {
        [System.IO.File]::WriteAllText($tempFile, $normalized, [System.Text.UTF8Encoding]::new($false))
        & $openssl.Source pkey -in $tempFile -check -noout *> $null
        if ($LASTEXITCODE -ne 0) {
            Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM is not a valid PKCS#8 RSA private key."
        }
        $text = & $openssl.Source pkey -in $tempFile -text -noout 2>$null
        if ($LASTEXITCODE -ne 0 -or ($text -join "`n") -notmatch 'Private-Key:\s*\((\d+) bit') {
            Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM could not be sized."
        }
        $bits = [int]$Matches[1]
        if ($bits -lt 2048) {
            Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must be RSA-2048 or stronger."
        }
    } finally {
        Remove-Item -LiteralPath $tempFile -Force -ErrorAction SilentlyContinue
    }
}

function Test-MasterKey([string]$value) {
    try {
        $bytes = [Convert]::FromBase64String($value)
        if ($bytes.Length -ne 32) {
            Fail "ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes."
        }
    } catch {
        if ([Text.Encoding]::UTF8.GetByteCount($value) -ne 32) {
            Fail "ORYNX_SECRETS_MASTER_KEY must be base64 for exactly 32 bytes or exactly 32 UTF-8 bytes."
        }
    }
}

function ConvertTo-Base64([string]$value) {
    return [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($value))
}

function New-SecretObject([string]$name, [hashtable]$data) {
    $encoded = @{}
    foreach ($key in $data.Keys) {
        $encoded[$key] = ConvertTo-Base64 ([string]$data[$key])
    }
    return [ordered]@{
        apiVersion = "v1"
        kind = "Secret"
        metadata = @{ name = $name; namespace = $Namespace }
        type = "Opaque"
        data = $encoded
    }
}

if ($Context -match '(^|[-_.])(prod|production)([-_.]|$)' ) {
    Fail "No production target is accepted by this staging provisioning script."
}

$values = Read-EnvironmentFile $EnvironmentFile
$postgresDb = Get-RequiredValue $values "POSTGRES_DB"
$postgresUser = Get-RequiredValue $values "POSTGRES_USER"
$postgresPassword = Get-RequiredValue $values "POSTGRES_PASSWORD"
$springUser = Get-RequiredValue $values "SPRING_DATASOURCE_USERNAME"
$springPassword = Get-RequiredValue $values "SPRING_DATASOURCE_PASSWORD"
$nvidiaKey = Get-RequiredValue $values "NVIDIA_API_KEY"
$jwtPem = Get-RequiredValue $values "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM"
$internalToken = Get-RequiredValue $values "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN"
$masterKey = Get-RequiredValue $values "ORYNX_SECRETS_MASTER_KEY"
$oauthState = Get-RequiredValue $values "ORYNX_CONNECTORS_OAUTH_STATE_SECRET"
$googleClientId = Get-RequiredValue $values "GOOGLE_OAUTH_CLIENT_ID"
$googleClientSecret = Get-RequiredValue $values "GOOGLE_OAUTH_CLIENT_SECRET"

if ([Text.Encoding]::UTF8.GetByteCount($internalToken) -lt 32) {
    Fail "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must contain at least 32 bytes."
}
if ([Text.Encoding]::UTF8.GetByteCount($oauthState) -lt 32) {
    Fail "ORYNX_CONNECTORS_OAUTH_STATE_SECRET must contain at least 32 bytes."
}
Test-MasterKey $masterKey
Test-Pkcs8RsaPrivateKey $jwtPem

$kubectl = Get-Command kubectl -ErrorAction SilentlyContinue
if (-not $kubectl) {
    Fail "kubectl is required for staging context and Secret verification."
}
$contextServer = & $kubectl.Source config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$contextServer)) {
    Fail "The supplied Kubernetes context is unavailable."
}
if ([string]$contextServer -cne $ExpectedClusterServer) {
    Fail "The selected context server does not match the supplied staging API server."
}
$namespaceEnvironment = & $kubectl.Source "--context=$Context" get namespace $Namespace -o 'jsonpath={.metadata.labels.orynx\.io/environment}' 2>$null
if ($LASTEXITCODE -ne 0 -or [string]$namespaceEnvironment -cne "staging") {
    Fail "Namespace 'orynx' must exist and carry orynx.io/environment=staging."
}

$flywayUser = if ($values.ContainsKey("SPRING_FLYWAY_USER") -and -not (Test-Placeholder ([string]$values["SPRING_FLYWAY_USER"]))) {
    [string]$values["SPRING_FLYWAY_USER"]
} else { $springUser }
$flywayPassword = if ($values.ContainsKey("SPRING_FLYWAY_PASSWORD") -and -not (Test-Placeholder ([string]$values["SPRING_FLYWAY_PASSWORD"]))) {
    [string]$values["SPRING_FLYWAY_PASSWORD"]
} else { $springPassword }

$tlsRequired = [string]::IsNullOrWhiteSpace($TLSCertFile) -or [string]::IsNullOrWhiteSpace($TLSKeyFile)
if ($tlsRequired) {
    Fail "TLS certificate and private-key files are required."
}
if (-not (Test-Path -LiteralPath $TLSCertFile -PathType Leaf)) {
    Fail "TLS certificate file not found."
}
if (-not (Test-Path -LiteralPath $TLSKeyFile -PathType Leaf)) {
    Fail "TLS private-key file not found."
}
$openssl = Get-Command openssl -ErrorAction SilentlyContinue
if (-not $openssl) {
    Fail "OpenSSL is required to validate the TLS certificate and private key."
}
& $openssl.Source x509 -in $TLSCertFile -noout *> $null
if ($LASTEXITCODE -ne 0) {
    Fail "The supplied TLS certificate file is invalid."
}
& $openssl.Source pkey -in $TLSKeyFile -check -noout *> $null
if ($LASTEXITCODE -ne 0) {
    Fail "The supplied TLS private-key file is invalid."
}
$certModulus = (& $openssl.Source x509 -in $TLSCertFile -noout -modulus 2>$null | Out-String).Trim()
$keyModulus = (& $openssl.Source rsa -in $TLSKeyFile -noout -modulus 2>$null | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($certModulus) -or
    [string]::IsNullOrWhiteSpace($keyModulus) -or $certModulus -cne $keyModulus) {
    Fail "TLS certificate and private-key do not match."
}

$secretSpecs = @(
    @{ Name = "postgres-secret"; Data = @{ POSTGRES_USER = $postgresUser; POSTGRES_PASSWORD = $postgresPassword } },
    @{ Name = "orynx-db-secret"; Data = @{ SPRING_DATASOURCE_USERNAME = $springUser; SPRING_DATASOURCE_PASSWORD = $springPassword; SPRING_FLYWAY_USER = $flywayUser; SPRING_FLYWAY_PASSWORD = $flywayPassword } },
    @{ Name = "auth-service-secret"; Data = @{ ORYNX_AUTH_JWT_PRIVATE_KEY_PEM = $jwtPem } },
    @{ Name = "orchestrator-service-secret"; Data = @{ ORYNX_SECRETS_MASTER_KEY = $masterKey; ORYNX_INTERNAL_SERVICE_AUTH_TOKEN = $internalToken; NVIDIA_API_KEY = $nvidiaKey; ORYNX_CONNECTORS_OAUTH_STATE_SECRET = $oauthState; GOOGLE_OAUTH_CLIENT_ID = $googleClientId; GOOGLE_OAUTH_CLIENT_SECRET = $googleClientSecret } },
    @{ Name = "execution-service-secret"; Data = @{ ORYNX_SECRETS_MASTER_KEY = $masterKey; ORYNX_INTERNAL_SERVICE_AUTH_TOKEN = $internalToken } },
    @{ Name = "planning-service-secret"; Data = @{ NVIDIA_API_KEY = $nvidiaKey; ORYNX_INTERNAL_SERVICE_AUTH_TOKEN = $internalToken } },
    @{ Name = "memory-service-secret"; Data = @{ ORYNX_INTERNAL_SERVICE_AUTH_TOKEN = $internalToken } }
)

$registryValues = @("REGISTRY_SERVER", "REGISTRY_USERNAME", "REGISTRY_PASSWORD") | ForEach-Object {
    if ($values.ContainsKey($_) -and -not (Test-Placeholder ([string]$values[$_])) ) { $_ }
}
if (@($registryValues).Count -gt 0 -and @($registryValues).Count -ne 3) {
    Fail "REGISTRY_SERVER, REGISTRY_USERNAME, and REGISTRY_PASSWORD must all be supplied together."
}

foreach ($spec in $secretSpecs) {
    & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $spec.Name -o 'jsonpath={.metadata.name}' 2>$null
    $exists = $LASTEXITCODE -eq 0
    if ($exists -and -not $ConfirmOverwrite) {
        Fail "Existing Secret '$($spec.Name)' would be overwritten. Use -ConfirmOverwrite only after explicit approval."
    }
    if ($exists) {
        $type = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $spec.Name -o 'jsonpath={.type}' 2>$null
        if ([string]$type -ne "Opaque") {
            Fail "Existing Secret '$($spec.Name)' has an unexpected type."
        }
    }
}

& $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret "orynx-staging-tls" -o 'jsonpath={.metadata.name}' 2>$null
$tlsExists = $LASTEXITCODE -eq 0
if ($tlsExists -and -not $ConfirmOverwrite) {
    Fail "Existing Secret 'orynx-staging-tls' would be overwritten. Use -ConfirmOverwrite only after explicit approval."
}
if ($tlsExists) {
    $tlsType = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret "orynx-staging-tls" -o 'jsonpath={.type}' 2>$null
    if ([string]$tlsType -ne "kubernetes.io/tls") {
        Fail "Existing Secret 'orynx-staging-tls' has an unexpected type."
    }
}

if (@($registryValues).Count -eq 3) {
    & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $RegistryPullSecretName -o 'jsonpath={.metadata.name}' 2>$null
    $registryExists = $LASTEXITCODE -eq 0
    if ($registryExists -and -not $ConfirmOverwrite) {
        Fail "Existing registry pull Secret '$RegistryPullSecretName' would be overwritten. Use -ConfirmOverwrite only after explicit approval."
    }
    if ($registryExists) {
        $registryType = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $RegistryPullSecretName -o 'jsonpath={.type}' 2>$null
        if ([string]$registryType -ne "kubernetes.io/dockerconfigjson") {
            Fail "Existing registry pull Secret '$RegistryPullSecretName' has an unexpected type."
        }
    }
}

if ($DryRun) {
    Write-Output "DRY_RUN: context and namespace verified; no Secrets would be created."
    foreach ($spec in $secretSpecs) {
        Write-Output "DRY_RUN: Secret $($spec.Name) validated."
    }
    Write-Output "DRY_RUN: TLS Secret orynx-staging-tls validated."
    return
}

if (-not $ConfirmCreate) {
    Fail "Secret creation requires -ConfirmCreate."
}
if (-not $PSCmdlet.ShouldProcess("staging namespace '$Namespace' on context '$Context'", "create or update required Kubernetes Secrets")) {
    return
}

foreach ($spec in $secretSpecs) {
    $object = New-SecretObject $spec.Name $spec.Data
    $json = $object | ConvertTo-Json -Depth 8 -Compress
    $json | & $kubectl.Source "--context=$Context" "--namespace=$Namespace" apply -f -
    if ($LASTEXITCODE -ne 0) {
        Fail "Failed to provision Secret '$($spec.Name)'."
    }
}

$tlsObject = [ordered]@{
    apiVersion = "v1"
    kind = "Secret"
    metadata = @{ name = "orynx-staging-tls"; namespace = $Namespace }
    type = "kubernetes.io/tls"
    data = @{
        "tls.crt" = ConvertTo-Base64 ([System.IO.File]::ReadAllText($TLSCertFile))
        "tls.key" = ConvertTo-Base64 ([System.IO.File]::ReadAllText($TLSKeyFile))
    }
}
($tlsObject | ConvertTo-Json -Depth 8 -Compress) | & $kubectl.Source "--context=$Context" "--namespace=$Namespace" apply -f -
if ($LASTEXITCODE -ne 0) {
    Fail "Failed to provision TLS Secret 'orynx-staging-tls'."
}

if (@($registryValues).Count -eq 3) {
    $dockerConfig = [ordered]@{
        auths = @{
            ([string]$values["REGISTRY_SERVER"]) = @{
                username = [string]$values["REGISTRY_USERNAME"]
                password = [string]$values["REGISTRY_PASSWORD"]
                auth = ConvertTo-Base64 (([string]$values["REGISTRY_USERNAME"]) + ":" + ([string]$values["REGISTRY_PASSWORD"]))
            }
        }
    }
    $registryObject = [ordered]@{
        apiVersion = "v1"
        kind = "Secret"
        metadata = @{ name = $RegistryPullSecretName; namespace = $Namespace }
        type = "kubernetes.io/dockerconfigjson"
        data = @{ ".dockerconfigjson" = ConvertTo-Base64 ($dockerConfig | ConvertTo-Json -Depth 8 -Compress) }
    }
    ($registryObject | ConvertTo-Json -Depth 8 -Compress) | & $kubectl.Source "--context=$Context" "--namespace=$Namespace" apply -f -
    if ($LASTEXITCODE -ne 0) {
        Fail "Failed to provision registry pull Secret '$RegistryPullSecretName'."
    }
}

foreach ($name in (@($secretSpecs | ForEach-Object { $_.Name }) + @("orynx-staging-tls"))) {
    $type = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $name -o 'jsonpath={.type}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace([string]$type)) {
        Fail "Post-create Secret verification failed: $name"
    }
}
if (@($registryValues).Count -eq 3) {
    $registryType = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $RegistryPullSecretName -o 'jsonpath={.type}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]$registryType -ne "kubernetes.io/dockerconfigjson") {
        Fail "Post-create registry pull Secret verification failed."
    }
}
Write-Output "SECRET_PROVISIONING_COMPLETE: required Secret names and types verified; Secret values were not displayed."
