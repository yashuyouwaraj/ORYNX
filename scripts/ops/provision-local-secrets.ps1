<#
.SYNOPSIS
  Validation-first local Docker Desktop Kubernetes Secret provisioning.
.DESCRIPTION
  Does NOT modify or replace external staging Secret provisioning.
  -DryRun is read-only. Requires -ConfirmCreate to create Secrets.
  Never prints Secret values, rejects missing/placeholder values, rejects .env,
  and refuses to overwrite existing Secrets without -ConfirmOverwrite.
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [Parameter(Mandatory = $true)]
    [string]$EnvironmentFile,

    [string]$Context = "docker-desktop",
    [string]$ExpectedClusterServer = "https://127.0.0.1:6443",

    [ValidateSet("orynx")]
    [string]$Namespace = "orynx",

    [switch]$DryRun,
    [switch]$ConfirmCreate,
    [switch]$ConfirmOverwrite
)

$ErrorActionPreference = "Stop"

function Fail([string]$message) {
    throw $message
}

function Test-Placeholder([string]$value) {
    return [string]::IsNullOrWhiteSpace($value) -or
        $value.StartsWith("replace_with_", [StringComparison]::OrdinalIgnoreCase) -or
        $value.StartsWith("REPLACE_WITH_", [StringComparison]::Ordinal)
}

function Read-EnvironmentFile([string]$path) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        Fail "Environment file not found: $path"
    }
    $leaf = Split-Path -Leaf $path
    if ($leaf -ceq ".env") {
        Fail "Refusing to read repository '.env'. Use %USERPROFILE%\.orynx\secrets\docker-desktop.secrets.env (via scripts/ops/select-env.ps1 -Environment docker-desktop) instead."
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
        Fail "Missing or placeholder required local Secret variable: $key"
    }
    return [string]$values[$key]
}

function Test-MasterKey([string]$value) {
    try {
        $bytes = [Convert]::FromBase64String($value)
    } catch [System.FormatException] {
        Fail "ORYNX_SECRETS_MASTER_KEY must be base64-encoded 32 bytes."
    }
    if ($bytes.Length -ne 32) {
        Fail "ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes."
    }
}

function Test-Pkcs8RsaPrivateKey([string]$pem) {
    $normalized = $pem.Replace('\n', "`n")
    if ($normalized -notmatch '-----BEGIN PRIVATE KEY-----' -or $normalized -notmatch '-----END PRIVATE KEY-----') {
        Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must be a PKCS#8 PEM private key."
    }
    $derText = $normalized.Replace('-----BEGIN PRIVATE KEY-----', '').Replace('-----END PRIVATE KEY-----', '') -replace '\s', ''
    $key = $null
    try {
        $der = [Convert]::FromBase64String($derText)
        $key = [System.Security.Cryptography.CngKey]::Import(
            $der,
            [System.Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob
        )
        if ($key.Algorithm.Algorithm -ne 'RSA' -or $key.KeySize -lt 2048) {
            Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must be RSA-2048 or stronger."
        }
    } catch [System.FormatException] {
        Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM is not a valid base64 PKCS#8 key."
    } catch [System.Security.Cryptography.CryptographicException] {
        Fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM is not a valid PKCS#8 RSA private key."
    } finally {
        if ($key) {
            $key.Dispose()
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

if ($Context -match '(^|[-_.])(prod|production)([-_.]|$)' -or $Context -cne "docker-desktop") {
    Fail "Only the 'docker-desktop' Kubernetes context is accepted by this local Secret script."
}
if ($ExpectedClusterServer -cne "https://127.0.0.1:6443") {
    Fail "Unexpected local API server; expected 'https://127.0.0.1:6443'."
}

$values = Read-EnvironmentFile $EnvironmentFile
$postgresUser = Get-RequiredValue $values "POSTGRES_USER"
$postgresPassword = Get-RequiredValue $values "POSTGRES_PASSWORD"
$springUser = Get-RequiredValue $values "SPRING_DATASOURCE_USERNAME"
$springPassword = Get-RequiredValue $values "SPRING_DATASOURCE_PASSWORD"
$jwtPem = Get-RequiredValue $values "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM"
$masterKey = Get-RequiredValue $values "ORYNX_SECRETS_MASTER_KEY"
$internalToken = Get-RequiredValue $values "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN"
$oauthState = Get-RequiredValue $values "ORYNX_CONNECTORS_OAUTH_STATE_SECRET"
$nvidiaKey = Get-RequiredValue $values "NVIDIA_API_KEY"
$googleClientId = Get-RequiredValue $values "GOOGLE_OAUTH_CLIENT_ID"
$googleClientSecret = Get-RequiredValue $values "GOOGLE_OAUTH_CLIENT_SECRET"

$flywayUser = if ($values.ContainsKey("SPRING_FLYWAY_USER") -and -not (Test-Placeholder ([string]$values["SPRING_FLYWAY_USER"]))) {
    [string]$values["SPRING_FLYWAY_USER"]
} else { $springUser }
$flywayPassword = if ($values.ContainsKey("SPRING_FLYWAY_PASSWORD") -and -not (Test-Placeholder ([string]$values["SPRING_FLYWAY_PASSWORD"]))) {
    [string]$values["SPRING_FLYWAY_PASSWORD"]
} else { $springPassword }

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
    Fail "kubectl is required for local context and Secret verification."
}
$contextServer = (& $kubectl.Source config view --minify "--context=$Context" -o 'jsonpath={.clusters[0].cluster.server}' 2>$null | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $contextServer -cne $ExpectedClusterServer) {
    Fail "Selected context server '$contextServer' does not match expected local API server '$ExpectedClusterServer'."
}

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

$nsExists = Test-KubeExists @("--context=$Context", "get", "namespace", $Namespace, "-o", "jsonpath={.metadata.name}")
if ($nsExists) {
    $nsEnv = (& $kubectl.Source "--context=$Context" get namespace $Namespace -o 'jsonpath={.metadata.labels.orynx\.io/environment}' 2>$null | Out-String).Trim()
    if ($nsEnv -cne "docker-desktop") {
        Fail "Existing namespace '$Namespace' carries orynx.io/environment='$nsEnv' (expected 'docker-desktop'). Refusing to touch it."
    }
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

function Get-ExistingSecretData([string]$name) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $raw = & $kubectl.Source "--context=$Context" "--namespace=$Namespace" get secret $name -o json 2>$null
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace(($raw -join ""))) {
            return $null
        }
    } finally {
        $ErrorActionPreference = $prev
    }
    $obj = ($raw -join "`n") | ConvertFrom-Json
    if ([string]$obj.type -cne "Opaque") {
        Fail "Existing Secret '$name' has unexpected type '$($obj.type)' (expected 'Opaque')."
    }
    $map = @{}
    if ($null -ne $obj.data) {
        foreach ($prop in $obj.data.PSObject.Properties) {
            $map[$prop.Name] = [string]$prop.Value
        }
    }
    return $map
}

$plan = @()
foreach ($spec in $secretSpecs) {
    $existing = if ($nsExists) { Get-ExistingSecretData $spec.Name } else { $null }
    if ($null -eq $existing) {
        $plan += @{ Spec = $spec; Action = "create" }
        continue
    }
    $missingKeys = @()
    $mismatchedKeys = @()
    foreach ($key in $spec.Data.Keys) {
        if (-not $existing.ContainsKey($key) -or [string]::IsNullOrWhiteSpace([string]$existing[$key])) {
            $missingKeys += $key
            continue
        }
        $expectedB64 = ConvertTo-Base64 ([string]$spec.Data[$key])
        if ([string]$existing[$key] -cne $expectedB64) {
            $mismatchedKeys += $key
        }
    }
    if ($missingKeys.Count -gt 0) {
        Fail "Existing Secret '$($spec.Name)' is missing required key(s): $(($missingKeys | Sort-Object) -join ', '). Pass -ConfirmOverwrite only after explicit review to replace."
    }
    if ($mismatchedKeys.Count -gt 0) {
        if (-not $ConfirmOverwrite) {
            Fail "Existing Secret '$($spec.Name)' differs from environment file on key(s): $(($mismatchedKeys | Sort-Object) -join ', ') (values redacted). Pass -ConfirmOverwrite only after explicit confirmation."
        }
        $plan += @{ Spec = $spec; Action = "update" }
    } else {
        $plan += @{ Spec = $spec; Action = "reuse" }
    }
}

$toCreate = @($plan | Where-Object { $_.Action -eq "create" })
$toUpdate = @($plan | Where-Object { $_.Action -eq "update" })
$toReuse = @($plan | Where-Object { $_.Action -eq "reuse" })

if ($DryRun) {
    Write-Output "DRY_RUN: local context '$Context' and Secret inputs validated; no cluster resources created or modified."
    foreach ($item in $plan) {
        switch ($item.Action) {
            "reuse"  { Write-Output "SECRET_REUSED: $($item.Spec.Name) (valid, matches environment file; values redacted)." }
            "create" { Write-Output "DRY_RUN: Secret $($item.Spec.Name) missing; would be created (values redacted)." }
            "update" { Write-Output "DRY_RUN: Secret $($item.Spec.Name) differs; would be overwritten due to -ConfirmOverwrite (values redacted)." }
        }
    }
    return
}

if (-not $ConfirmCreate -and ($toCreate.Count -gt 0 -or $toUpdate.Count -gt 0)) {
    Fail "Secret creation/update requires -ConfirmCreate (or use -DryRun for read-only validation)."
}
if ($toCreate.Count -eq 0 -and $toUpdate.Count -eq 0) {
    foreach ($item in $toReuse) {
        Write-Output "SECRET_REUSED: $($item.Spec.Name) (valid, unchanged; values redacted)."
    }
    Write-Output "LOCAL_SECRETS_READY: $($toReuse.Count)/7 existing Secrets reused without modification; Secret values were never displayed."
    return
}
if (-not $PSCmdlet.ShouldProcess("local namespace '$Namespace' on context '$Context'", "create missing ($($toCreate.Count)) or update approved ($($toUpdate.Count)) local Kubernetes Secrets")) {
    return
}

if (-not $nsExists) {
    $nsObj = [ordered]@{
        apiVersion = "v1"
        kind = "Namespace"
        metadata = @{
            name = $Namespace
            labels = @{
                "app.kubernetes.io/part-of" = "orynx"
                "app.kubernetes.io/managed-by" = "kubectl"
                "orynx.io/environment" = "docker-desktop"
                "pod-security.kubernetes.io/audit" = "baseline"
                "pod-security.kubernetes.io/warn" = "baseline"
            }
        }
    }
    ($nsObj | ConvertTo-Json -Depth 6 -Compress) | & $kubectl.Source "--context=$Context" apply -f -
    if ($LASTEXITCODE -ne 0) {
        Fail "Failed to create local namespace '$Namespace'."
    }
}

foreach ($item in $plan) {
    if ($item.Action -eq "reuse") {
        Write-Output "SECRET_REUSED: $($item.Spec.Name) (valid, unchanged; values redacted)."
        continue
    }
    $json = (New-SecretObject $item.Spec.Name $item.Spec.Data) | ConvertTo-Json -Depth 8 -Compress
    $json | & $kubectl.Source "--context=$Context" "--namespace=$Namespace" apply -f -
    if ($LASTEXITCODE -ne 0) {
        Fail "Failed to provision local Secret '$($item.Spec.Name)'."
    }
    Write-Output "SECRET_$($item.Action.ToUpperInvariant())D: $($item.Spec.Name) (values redacted)."
}

Write-Output "LOCAL_SECRETS_READY: created=$($toCreate.Count) updated=$($toUpdate.Count) reused=$($toReuse.Count); Secret values were never displayed."
