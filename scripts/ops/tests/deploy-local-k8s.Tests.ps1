$ErrorActionPreference = "Stop"

$opsDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$deployScript = Join-Path $opsDir "deploy-local-k8s.ps1"
$imageScript = Join-Path $opsDir "verify-local-images.ps1"
$secretScript = Join-Path $opsDir "provision-local-secrets.ps1"

$deployText = Get-Content -LiteralPath $deployScript -Raw
$imageText = Get-Content -LiteralPath $imageScript -Raw
$secretText = Get-Content -LiteralPath $secretScript -Raw

$count = 0
function Assert-Check([string]$name, [scriptblock]$body) {
    $script:count++
    & $body
    Write-Output "[PASS] $name"
}

function Invoke-ExpectFail([string]$scriptPath, [string[]]$scriptArgs, [string]$expectedPattern, [string]$forbiddenText = "") {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & powershell.exe -NoProfile -File $scriptPath @scriptArgs 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = ($output | ForEach-Object { [string]$_ }) -join "`n"
    if ($code -eq 0) {
        throw "Expected failure for $scriptPath ($($scriptArgs -join ' ')), but it succeeded."
    }
    if ($expectedPattern -and $text -notmatch $expectedPattern) {
        throw "Output did not match '$expectedPattern'. Actual: $text"
    }
    if ($forbiddenText -and $text.Contains($forbiddenText)) {
        throw "Output leaked forbidden secret value!"
    }
}

$tempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("orynx-local-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tempDir | Out-Null

try {
    Assert-Check "rejects production context in deploy script" {
        Invoke-ExpectFail $deployScript @("-Context", "prod-cluster") "Only the 'docker-desktop' Kubernetes context"
    }
    Assert-Check "rejects non-local API server in deploy script" {
        Invoke-ExpectFail $deployScript @("-ExpectedClusterServer", "https://staging.example.com:6443") "Unexpected local API server"
    }
    Assert-Check "rejects production context in image verifier" {
        Invoke-ExpectFail $imageScript @("-Context", "production") "Only the 'docker-desktop' Kubernetes context"
    }
    Assert-Check "rejects production context in secret script" {
        Invoke-ExpectFail $secretScript @("-EnvironmentFile", "dummy.env", "-Context", "prod") "Only the 'docker-desktop' Kubernetes context"
    }
    Assert-Check "requires -ConfirmLocal when -Apply is specified" {
        Invoke-ExpectFail $deployScript @("-Apply") "requires both -Apply and -ConfirmLocal"
    }
    Assert-Check "rejects mutable or missing local image overlay" {
        $badOverlay = Join-Path $tempDir "bad-overlay"
        New-Item -ItemType Directory -Path $badOverlay | Out-Null
        Set-Content -LiteralPath (Join-Path $badOverlay "kustomization.yaml") -Value @"
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - dep.yaml
"@
        Set-Content -LiteralPath (Join-Path $badOverlay "dep.yaml") -Value @"
apiVersion: apps/v1
kind: Deployment
metadata:
  name: auth-service
  namespace: orynx
spec:
  template:
    spec:
      containers:
        - name: auth-service
          image: orynx-auth-service:latest
          imagePullPolicy: Never
"@
        Invoke-ExpectFail $imageScript @("-OverlayPath", $badOverlay, "-SkipRuntimeCheck") "Mutable :latest tag rejected"
    }
    Assert-Check "rejects .env file in secret script" {
        $dotEnv = Join-Path $tempDir ".env"
        Set-Content -LiteralPath $dotEnv -Value "POSTGRES_PASSWORD=do-not-read-this"
        Invoke-ExpectFail $secretScript @("-EnvironmentFile", $dotEnv, "-DryRun") "Refusing to read repository '.env'" "do-not-read-this"
    }
    Assert-Check "rejects missing/placeholder secret config without echoing sentinel value" {
        $badEnv = Join-Path $tempDir "local-bad.env"
        $sentinel = "SENTINEL_SECRET_VALUE_SHOULD_NEVER_ECHO_12345"
        Set-Content -LiteralPath $badEnv -Value @"
POSTGRES_USER=localuser
POSTGRES_PASSWORD=$sentinel
SPRING_DATASOURCE_USERNAME=localuser
SPRING_DATASOURCE_PASSWORD=replace_with_password
"@
        Invoke-ExpectFail $secretScript @("-EnvironmentFile", $badEnv, "-DryRun") "Missing or placeholder" $sentinel
    }
    Assert-Check "no destructive PVC/PV/namespace deletion in local scripts" {
        foreach ($txt in @($deployText, $imageText, $secretText)) {
            if ($txt -match '(?i)kubectl[^\r\n]*delete\s+(pvc|persistentvolume|pv|ns|namespace)') {
                throw "Destructive kubectl delete operation found in local script."
            }
        }
    }
    Assert-Check "dry-run and validation-only defaults present" {
        if (-not $deployText.Contains("VALIDATION_ONLY")) {
            throw "deploy-local-k8s.ps1 missing VALIDATION_ONLY default"
        }
        if (-not $secretText.Contains("DRY_RUN")) {
            throw "provision-local-secrets.ps1 missing DRY_RUN guard"
        }
        if (-not $secretText.Contains("-ConfirmOverwrite")) {
            throw "provision-local-secrets.ps1 missing overwrite protection"
        }
    }
    Assert-Check "existing valid Secrets are reused without overwrite" {
        if (-not $secretText.Contains("SECRET_REUSED") -or -not $secretText.Contains('Action = "reuse"')) {
            throw "provision-local-secrets.ps1 missing idempotent Secret reuse path"
        }
        if (-not $secretText.Contains("LOCAL_SECRETS_READY")) {
            throw "provision-local-secrets.ps1 missing idempotent summary"
        }
    }
    Assert-Check "incomplete Secrets fail with redacted missing key names" {
        if (-not $secretText.Contains("is missing required key(s):")) {
            throw "provision-local-secrets.ps1 missing incomplete Secret key reporting"
        }
    }
    Assert-Check "mismatched Secrets refuse silent overwrite and require ConfirmOverwrite" {
        if (-not $secretText.Contains("differs from environment file on key(s):") -or -not $secretText.Contains("values redacted")) {
            throw "provision-local-secrets.ps1 missing redacted mismatch guard"
        }
        if (-not $secretText.Contains('Action = "update"')) {
            throw "provision-local-secrets.ps1 missing explicit overwrite update path"
        }
    }
    Assert-Check "deploy script handles missing and existing valid Secrets idempotently" {
        if (-not $deployText.Contains("SECRET_PROVISIONING_MISSING") -or -not $deployText.Contains("reused without overwrite")) {
            throw "deploy-local-k8s.ps1 missing idempotent Secret handling"
        }
        if ($deployText.Contains("-ConfirmOverwrite")) {
            throw "deploy-local-k8s.ps1 must never pass -ConfirmOverwrite automatically"
        }
    }
} finally {
    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Output "=== Docker Desktop local K8s safety tests: $count/14 passed ==="
