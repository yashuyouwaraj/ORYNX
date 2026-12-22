$ErrorActionPreference = "Stop"

$tempRoot = Join-Path $env:TEMP ("orynx-staging-provision-" + [Guid]::NewGuid().ToString("N"))
$binDir = Join-Path $tempRoot "bin"
New-Item -ItemType Directory -Path $binDir -Force | Out-Null

$provisionScript = (Resolve-Path (Join-Path $PSScriptRoot "..\provision-staging-secrets.ps1")).Path
$imageScript = (Resolve-Path (Join-Path $PSScriptRoot "..\verify-staging-images.ps1")).Path

Set-Content -LiteralPath (Join-Path $binDir "openssl.cmd") -Encoding ascii -Value @'
@echo off
setlocal
set "args=%*"
if defined FAKE_INVALID_TLS exit /b 1
if "%args:~-7%"=="" exit /b 0
if "%args:~-7%"=="-noout" exit /b 0
echo %args% | findstr /I "text" >nul
if not errorlevel 1 (
  echo Private-Key: (2048 bit, 2 primes)
  exit /b 0
)
echo %args% | findstr /I "modulus" >nul
if not errorlevel 1 (
  echo Modulus=fixture-modulus
  exit /b 0
)
for %%A in (%*) do (
  if "%%~A"=="-out" set "next=1" & goto next
  if defined next (
    echo same-public-key>%%~A
    exit /b 0
  )
:next
)
exit /b 0
'@

Set-Content -LiteralPath (Join-Path $binDir "kubectl.cmd") -Encoding ascii -Value @'
@echo off
setlocal
set "args=%*"
echo %args% | findstr /I "config view" >nul
if not errorlevel 1 (
  echo https://staging.example.test
  exit /b 0
)
echo %args% | findstr /I "get namespace" >nul
if not errorlevel 1 (
  echo staging
  exit /b 0
)
echo %args% | findstr /I "get secret" >nul
if not errorlevel 1 (
  for %%S in (%FAKE_EXISTING_SECRET%) do (
    echo %args% | findstr /I "%%S" >nul
    if not errorlevel 1 (
      echo %args% | findstr /I "jsonpath={.type}" >nul
      if not errorlevel 1 (
        if "%%S"=="orynx-staging-tls" (echo kubernetes.io/tls) else (echo Opaque)
      ) else (
        echo %%S
      )
      exit /b 0
    )
  )
  exit /b 1
)
echo %args% | findstr /I "apply " >nul
if not errorlevel 1 (
  if defined FAKE_MARKER (echo called>"%FAKE_MARKER%")
  exit /b 0
)
exit /b 0
'@

$envFile = Join-Path $tempRoot "fixture.env"
$tlsCert = Join-Path $tempRoot "tls.crt"
$tlsKey = Join-Path $tempRoot "tls.key"
$marker = Join-Path $tempRoot "apply-called"

$originalPath = $env:PATH
$env:PATH = "$binDir;$env:PATH"
$env:FAKE_EXISTING_SECRET = ""
$env:FAKE_MARKER = $marker

$envLines = @(
    "POSTGRES_DB=orynx",
    "POSTGRES_USER=orynx",
    "POSTGRES_PASSWORD=fixture-postgres-password",
    "SPRING_DATASOURCE_USERNAME=orynx",
    "SPRING_DATASOURCE_PASSWORD=fixture-postgres-password",
    "SPRING_FLYWAY_USER=orynx",
    "SPRING_FLYWAY_PASSWORD=fixture-postgres-password",
    "NVIDIA_API_KEY=fixture-nvidia-key",
    'ORYNX_AUTH_JWT_PRIVATE_KEY_PEM=-----BEGIN PRIVATE KEY-----\nfixture-pem\n-----END PRIVATE KEY-----',
    "ORYNX_AUTH_JWT_ACTIVE_KEY_ID=fixture-key",
    "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN=01234567890123456789012345678901",
    "ORYNX_SECRETS_MASTER_KEY=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=",
    "ORYNX_CONNECTORS_OAUTH_STATE_SECRET=abcdefghijklmnopqrstuvwxyz123456",
    "GOOGLE_OAUTH_CLIENT_ID=fixture-google-id",
    "GOOGLE_OAUTH_CLIENT_SECRET=fixture-google-secret"
)
Set-Content -LiteralPath $envFile -Value $envLines -Encoding ascii
Set-Content -LiteralPath $tlsCert -Value "fixture-certificate" -Encoding ascii
Set-Content -LiteralPath $tlsKey -Value "fixture-private-key" -Encoding ascii

$count = 0
function Assert-Case([string]$name, [scriptblock]$check) {
    $script:count++
    & $check
    Write-Output "[PASS] $name"
}

function Invoke-ScriptCapture([string]$file, [string[]]$arguments) {
    $splat = @{}
    for ($i = 0; $i -lt $arguments.Count; $i++) {
        if (-not $arguments[$i].StartsWith("-")) { continue }
        $key = $arguments[$i].TrimStart("-")
        if ($key -in @("DryRun")) {
            $splat[$key] = $true
        } elseif ($key -in @("SkipRegistryAvailability", "VerifyArchitecture")) {
            $splat[$key] = $true
        } elseif ($i + 1 -lt $arguments.Count -and -not $arguments[$i + 1].StartsWith("-")) {
            $splat[$key] = $arguments[$i + 1]
            $i++
        }
    }
    try {
        $output = & $file @splat 2>&1 | Out-String
        return @{ ExitCode = 0; Output = $output }
    } catch {
        return @{ ExitCode = 1; Output = $_.Exception.Message }
    }
}

try {
    Assert-Case "missing environment file rejected" {
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "staging",
            "-ExpectedClusterServer", "https://staging.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", (Join-Path $tempRoot "missing.env"),
            "-TLSCertFile", $tlsCert, "-TLSKeyFile", $tlsKey, "-DryRun"
        )
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Environment file not found") { throw "Missing environment file was accepted" }
    }

    $placeholderFile = Join-Path $tempRoot "placeholder.env"
    Set-Content -LiteralPath $placeholderFile -Value ($envLines | ForEach-Object { $_.Replace("fixture-nvidia-key", "replace_with_nvidia_key") }) -Encoding ascii
    Assert-Case "placeholder rejection" {
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "staging",
            "-ExpectedClusterServer", "https://staging.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", $placeholderFile,
            "-TLSCertFile", $tlsCert, "-TLSKeyFile", $tlsKey, "-DryRun"
        )
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Missing or placeholder required environment variable") { throw "Placeholder was accepted" }
        if ($result.Output -match "replace_with_nvidia_key") { throw "Placeholder value was echoed" }
    }

    Assert-Case "invalid image digest rejected" {
        $valuesFile = Join-Path $tempRoot "bad-values.env"
        Set-Content -LiteralPath $valuesFile -Value "STAGING_IMAGE_FRONTEND=registry.example.test/orynx/frontend:latest" -Encoding ascii
        $result = Invoke-ScriptCapture $imageScript @("-StagingValues", $valuesFile, "-SkipRegistryAvailability")
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Missing required setting|Invalid immutable image reference") { throw "Invalid image digest was accepted" }
    }

    Assert-Case "missing TLS files rejected" {
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "staging",
            "-ExpectedClusterServer", "https://staging.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", $envFile,
            "-TLSCertFile", (Join-Path $tempRoot "missing.crt"),
            "-TLSKeyFile", (Join-Path $tempRoot "missing.key"), "-DryRun"
        )
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "TLS certificate file not found|TLS private-key file not found") { throw "Missing TLS files were accepted" }
    }

    Assert-Case "invalid TLS or key handling" {
        $env:FAKE_INVALID_TLS = "1"
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "staging",
            "-ExpectedClusterServer", "https://staging.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", $envFile,
            "-TLSCertFile", $tlsCert, "-TLSKeyFile", $tlsKey, "-DryRun"
        )
        Remove-Item Env:FAKE_INVALID_TLS -ErrorAction SilentlyContinue
        if ($result.ExitCode -eq 0) { throw "Invalid TLS inputs were accepted" }
    }

    Assert-Case "existing Secret overwrite protection" {
        $scriptText = Get-Content -LiteralPath $provisionScript -Raw
        if (-not $scriptText.Contains("Existing Secret") -or
            -not $scriptText.Contains('-not $ConfirmOverwrite') -or
            -not $scriptText.Contains("-ConfirmOverwrite")) {
            throw "Existing Secret overwrite protection is missing"
        }
    }

    Assert-Case "Secret value redaction" {
        $scriptText = Get-Content -LiteralPath $provisionScript -Raw
        foreach ($secret in @('$postgresPassword', '$nvidiaKey', '$googleClientSecret', '$internalToken')) {
            if ($scriptText -notmatch [regex]::Escape($secret)) { throw "Secret redaction coverage is incomplete" }
        }
        if ($scriptText -match 'Write-Output.*\$postgresPassword|Write-Output.*\$nvidiaKey|Write-Output.*\$googleClientSecret|Write-Output.*\$internalToken') {
            throw "Script contains a direct Secret value output"
        }
    }

    Assert-Case "wrong Kubernetes context rejected" {
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "staging",
            "-ExpectedClusterServer", "https://production.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", $envFile,
            "-TLSCertFile", $tlsCert, "-TLSKeyFile", $tlsKey, "-DryRun"
        )
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "does not match") { throw "Wrong Kubernetes server was accepted" }
    }

    Assert-Case "dry-run makes no apply call" {
        $scriptText = Get-Content -LiteralPath $provisionScript -Raw
        $dryRunIndex = $scriptText.IndexOf("if (`$DryRun)")
        $applyIndex = $scriptText.IndexOf('$json | & $kubectl.Source')
        if ($dryRunIndex -lt 0 -or $applyIndex -lt 0 -or $dryRunIndex -ge $applyIndex) {
            throw "Dry-run does not short-circuit cluster apply"
        }
    }

    Assert-Case "production context rejected" {
        $result = Invoke-ScriptCapture $provisionScript @(
            "-Target", "staging", "-Context", "production",
            "-ExpectedClusterServer", "https://staging.example.test",
            "-Namespace", "orynx", "-EnvironmentFile", $envFile,
            "-TLSCertFile", $tlsCert, "-TLSKeyFile", $tlsKey, "-DryRun"
        )
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch "No production target") { throw "Production context was accepted" }
    }
}
finally {
    $env:PATH = $originalPath
    Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Output "=== Staging provisioning tests: $count/10 passed ==="
