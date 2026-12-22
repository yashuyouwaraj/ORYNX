$ErrorActionPreference = "Stop"

$deployScript = (Resolve-Path (Join-Path $PSScriptRoot "..\deploy-staging-k8s.ps1")).Path
$validatorScript = (Resolve-Path (Join-Path $PSScriptRoot "..\..\..\infra\scripts\validate-kubernetes.py")).Path
$deployText = Get-Content -LiteralPath $deployScript -Raw
$count = 0

function Assert-Safety([string]$name, [scriptblock]$check) {
    $script:count++
    & $check
    Write-Output "[PASS] $name"
}

try {
    Assert-Safety "deployment confirmation is mandatory" {
        if (-not $deployText.Contains("Cluster changes require both -Apply and -ConfirmStaging")) {
            throw "Missing explicit deployment confirmation guard"
        }
    }
    Assert-Safety "production context is rejected" {
        if (-not $deployText.Contains("prod|production") -and
            -not $deployText.Contains("production")) {
            throw "Missing production context rejection"
        }
    }
    Assert-Safety "PVC deletion is absent" {
        if ($deployText -match '(?i)(delete.*(pvc|persistentvolume)|kubectl[^`r`n]*delete.*(pvc|pv))') {
            throw "Deployment script contains PVC/PV deletion"
        }
    }
    Assert-Safety "validation-only is default" {
        if (-not $deployText.Contains("if (-not `$Apply)") -or
            -not $deployText.Contains("VALIDATION_ONLY")) {
            throw "Validation-only default is missing"
        }
    }
    Assert-Safety "storage class gate exists" {
        if (-not $deployText.Contains("STAGING_STORAGE_CLASS") -or
            -not $deployText.Contains("get storageclass")) {
            throw "StorageClass verification is missing"
        }
    }
    Assert-Safety "registry pull Secret gate exists" {
        if (-not $deployText.Contains("STAGING_REGISTRY_PULL_SECRET") -or
            -not $deployText.Contains("kubernetes.io/dockerconfigjson")) {
            throw "Registry pull Secret verification is missing"
        }
    }
    Assert-Safety "required Secret and TLS verification exists" {
        if (-not $deployText.Contains('$requiredSecretKeys') -or
            -not $deployText.Contains("orynx-staging-tls") -or
            -not $deployText.Contains("kubernetes.io/tls")) {
            throw "Secret or TLS verification is missing"
        }
    }
    Assert-Safety "pre-deployment summary and PVC preservation output exists" {
        if (-not $deployText.Contains("PRE_DEPLOYMENT_SUMMARY") -or
            -not $deployText.Contains("PVC_PRESERVATION")) {
            throw "Pre-deployment summary is missing"
        }
    }
}
finally {
}

Write-Output "=== Deployment safety tests: $count/8 passed ==="
