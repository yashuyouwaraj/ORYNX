$ErrorActionPreference = "Stop"

$validator = Join-Path $PSScriptRoot "..\validate-env.ps1"
$tempRoot = Join-Path $env:TEMP ("orynx-env-validation-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tempRoot | Out-Null

$rsaFixture = [System.Security.Cryptography.RSACng]::new(2048)
try {
    $privateKeyDer = $rsaFixture.Key.Export([System.Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob)
    $privateKeyBase64 = [Convert]::ToBase64String($privateKeyDer)
    $privateKeyPem = "-----BEGIN PRIVATE KEY-----\n$privateKeyBase64\n-----END PRIVATE KEY-----"
} finally {
    $rsaFixture.Dispose()
}

$base = [ordered]@{
    POSTGRES_DB = "orynx"
    POSTGRES_USER = "orynx"
    POSTGRES_PASSWORD = "fixture-database-password"
    SPRING_DATASOURCE_USERNAME = "orynx"
    SPRING_DATASOURCE_PASSWORD = "fixture-database-password"
    NVIDIA_API_KEY = "fixture-nvidia-key"
    ORYNX_AUTH_JWT_PRIVATE_KEY_PEM = $privateKeyPem
    ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED = "false"
    ORYNX_AUTH_JWT_ACTIVE_KEY_ID = "fixture-key-1"
    ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED = "false"
    ORYNX_JWT_LEGACY_HS256_ENABLED = "false"
    ORYNX_INTERNAL_SERVICE_AUTH_TOKEN = "01234567890123456789012345678901"
    ORYNX_SECRETS_MASTER_KEY = "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE="
    ORYNX_CONNECTORS_OAUTH_STATE_SECRET = "abcdefghijklmnopqrstuvwxyz123456"
    ORYNX_CORS_ALLOWED_ORIGINS = "https://app.example.test"
    WEBSOCKET_ALLOWED_ORIGINS = "https://app.example.test"
    NEXT_PUBLIC_API_BASE_URL = "https://api.example.test"
    NEXT_PUBLIC_WS_BASE_URL = "https://api.example.test"
    ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI = "https://api.example.test/api/v1/connectors/oauth/google/callback"
    ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL = "https://app.example.test/integrations"
    GOOGLE_OAUTH_CLIENT_ID = "fixture-google-client"
    GOOGLE_OAUTH_CLIENT_SECRET = "fixture-google-secret"
    ORYNX_SECURITY_HSTS_ENABLED = "true"
    ORYNX_AUTH_BOOTSTRAP_ENABLED = "false"
}

function Invoke-Validator([string]$name, [System.Collections.IDictionary]$values, [bool]$production = $true) {
    $envFile = Join-Path $tempRoot "$name.env"
    $lines = foreach ($key in $values.Keys) { "$key=$($values[$key])" }
    Set-Content -LiteralPath $envFile -Value $lines -Encoding ascii
    $hashBefore = (Get-FileHash -LiteralPath $envFile -Algorithm SHA256).Hash
    $validatorArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $validator, "-File", $envFile)
    if ($production) { $validatorArgs += "-Production" }
    $output = (& "$PSHOME\powershell.exe" @validatorArgs 2>&1 | Out-String)
    $exitCode = $LASTEXITCODE
    $hashAfter = (Get-FileHash -LiteralPath $envFile -Algorithm SHA256).Hash
    if ($hashBefore -ne $hashAfter) { throw "Validator modified its input file" }
    if ($output.Contains("fixture-google-secret")) { throw "Validator exposed a secret value" }
    if ($output.Contains("replace_with_")) { throw "Validator exposed a placeholder value" }
    if ($values.Contains("ORYNX_AUTH_JWT_PRIVATE_KEY_PEM") -and
        $output.Contains($values["ORYNX_AUTH_JWT_PRIVATE_KEY_PEM"])) {
        throw "Validator exposed a JWT private key"
    }
    if ($exitCode -ne 0 -and $output -notmatch "\[FIX\]") {
        throw "Failed validation did not provide safe remediation instructions: $output"
    }
    return @{ Output = $output; ExitCode = $exitCode }
}

function Copy-Fixture([System.Collections.IDictionary]$source) {
    $copy = [ordered]@{}
    foreach ($key in $source.Keys) { $copy[$key] = $source[$key] }
    return $copy
}

try {
    $productionWithoutFileArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $validator, "-Production")
    $productionWithoutFileOutput = (& "$PSHOME\powershell.exe" @productionWithoutFileArgs 2>&1 | Out-String)
    if ($LASTEXITCODE -eq 0 -or
        $productionWithoutFileOutput -notmatch "Production validation requires an explicitly supplied environment file" -or
        $productionWithoutFileOutput -notmatch "\[FIX\] Pass the staging configuration with -File <path>\.") {
        throw "Production validation did not require an explicit environment file"
    }
    Write-Output "[PASS] production validation requires an explicit environment file"

    $result = Invoke-Validator "valid-production" $base
    if ($result.ExitCode -ne 0 -or $result.Output -notmatch "errors=0 warnings=0") {
        throw "Valid production fixture failed: $($result.Output)"
    }
    Write-Output "[PASS] valid production configuration"

    $case = Copy-Fixture $base
    $null = $case.Remove("ORYNX_AUTH_JWT_ACTIVE_KEY_ID")
    $result = Invoke-Validator "missing-key-id" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Production requires a stable ORYNX_AUTH_JWT_ACTIVE_KEY_ID") {
        throw "Missing persistent JWT key ID was not rejected"
    }
    Write-Output "[PASS] rejects missing persistent JWT key ID"

    $case = Copy-Fixture $base
    $null = $case.Remove("ORYNX_AUTH_JWT_PRIVATE_KEY_PEM")
    $validKeyPath = Join-Path $tempRoot "valid-private-key.pem"
    [System.IO.File]::WriteAllText($validKeyPath, $privateKeyPem.Replace('\n', "`n"))
    $case.ORYNX_AUTH_JWT_PRIVATE_KEY_PATH = $validKeyPath
    $result = Invoke-Validator "valid-private-key-path" $case
    if ($result.ExitCode -ne 0 -or $result.Output -notmatch "errors=0 warnings=0") {
        throw "Valid PKCS#8 private key path failed: $($result.Output)"
    }
    Write-Output "[PASS] validates PKCS#8 private key file"

    $case = Copy-Fixture $base
    $case.ORYNX_AUTH_JWT_PRIVATE_KEY_PEM = "-----BEGIN PRIVATE KEY-----\nnot-a-private-key\n-----END PRIVATE KEY-----"
    $result = Invoke-Validator "invalid-private-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Production RS256 signing key must be a valid PKCS#8 RSA private key") {
        throw "Malformed PKCS#8 private key was not rejected"
    }
    Write-Output "[PASS] rejects malformed PKCS#8 private key"

    $weakRsa = [System.Security.Cryptography.RSACng]::new(1024)
    try {
        $weakDer = $weakRsa.Key.Export([System.Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob)
        $weakPem = "-----BEGIN PRIVATE KEY-----`n$([Convert]::ToBase64String($weakDer))`n-----END PRIVATE KEY-----"
    } finally {
        $weakRsa.Dispose()
    }
    $case = Copy-Fixture $base
    $case.ORYNX_AUTH_JWT_PRIVATE_KEY_PEM = $weakPem
    $result = Invoke-Validator "weak-private-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "at least 2048 bits") {
        throw "RSA private key weaker than 2048 bits was not rejected"
    }
    Write-Output "[PASS] rejects RSA keys weaker than 2048 bits"

    $case = Copy-Fixture $base
    $case.ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED = "true"
    $result = Invoke-Validator "ephemeral-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Production requires ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false") {
        throw "Ephemeral JWT configuration was not rejected"
    }
    Write-Output "[PASS] rejects ephemeral JWT even with a persistent key"

    $case = Copy-Fixture $base
    $null = $case.Remove("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN")
    $case.ORYNX_CORS_ALLOWED_ORIGINS = "https://app.example.test/path"
    $case.NEXT_PUBLIC_API_BASE_URL = "http://api.example.test"
    $case.NEXT_PUBLIC_WS_BASE_URL = "http://api.example.test"
    $case.ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI = "http://api.example.test/api/v1/connectors/oauth/google/callback"
    $case.ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL = "http://app.example.test/integrations"
    $case.ORYNX_SECURITY_HSTS_ENABLED = "false"
    $case.ORYNX_AUTH_BOOTSTRAP_ENABLED = "true"
    $result = Invoke-Validator "strict-fields" $case
    foreach ($expected in @(
        "Production requires ORYNX_INTERNAL_SERVICE_AUTH_TOKEN",
        "ORYNX_CORS_ALLOWED_ORIGINS must contain only explicit HTTPS origins",
        "NEXT_PUBLIC_API_BASE_URL must be an explicit HTTPS URL",
        "NEXT_PUBLIC_WS_BASE_URL must be an explicit HTTPS URL",
        "Production Google OAuth callback must be HTTPS",
        "Production OAuth frontend redirect must be HTTPS",
        "Production requires ORYNX_SECURITY_HSTS_ENABLED=true",
        "Production requires ORYNX_AUTH_BOOTSTRAP_ENABLED=false"
    )) {
        if ($result.Output -notmatch [regex]::Escape($expected)) { throw "Missing validation result: $expected" }
    }
    Write-Output "[PASS] validates production fields independently of internal auth"

    $case = Copy-Fixture $base
    $case.ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI = "https://api.example.test/wrong-callback"
    $case.ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL = "https://app.example.test/wrong-page"
    $result = Invoke-Validator "incorrect-oauth-paths" $case
    if ($result.ExitCode -eq 0 -or
        $result.Output -notmatch "Production Google OAuth callback must be HTTPS and use the supported callback path" -or
        $result.Output -notmatch "Production OAuth frontend redirect must be HTTPS and use /integrations") {
        throw "Incorrect HTTPS OAuth paths were not rejected"
    }
    Write-Output "[PASS] rejects incorrect HTTPS OAuth paths"

    $case = Copy-Fixture $base
    $null = $case.Remove("NVIDIA_API_KEY")
    $result = Invoke-Validator "missing-required" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Missing required variable: NVIDIA_API_KEY") {
        throw "Missing required provider setting was not rejected"
    }
    Write-Output "[PASS] rejects missing required provider setting"

    $case = Copy-Fixture $base
    $case.ORYNX_SECRETS_MASTER_KEY = "too-short"
    $result = Invoke-Validator "bad-master-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes") {
        throw "Invalid AES master key length was not rejected"
    }
    Write-Output "[PASS] rejects invalid AES-256 master key length"

    $case = Copy-Fixture $base
    $case.ORYNX_SECRETS_MASTER_KEY = "replace_with_base64_32_byte_key"
    $result = Invoke-Validator "placeholder-master-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Production requires ORYNX_SECRETS_MASTER_KEY") {
        throw "Placeholder AES-256 master key was not rejected"
    }
    Write-Output "[PASS] rejects placeholder encryption key material"

    $case = Copy-Fixture $base
    $case.ORYNX_JWT_JWKS_URI = "replace_with_internal_jwks_url"
    $result = Invoke-Validator "optional-placeholder" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "Placeholder value still set for ORYNX_JWT_JWKS_URI") {
        throw "Placeholder in optional production setting was not rejected"
    }
    Write-Output "[PASS] rejects placeholders in optional production settings"

    $case = Copy-Fixture $base
    $case.ORYNX_JWT_LEGACY_HS256_ENABLED = "true"
    $case.Remove("JWT_SECRET")
    $result = Invoke-Validator "legacy-hs256-without-secret" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "JWT_SECRET must be at least 32 UTF-8 bytes when legacy HS256 is enabled") {
        throw "Missing legacy HS256 key was not rejected"
    }
    Write-Output "[PASS] requires a strong key when legacy HS256 is enabled"

    $case = Copy-Fixture $base
    $null = $case.Remove("ORYNX_AUTH_JWT_PRIVATE_KEY_PEM")
    $case.ORYNX_AUTH_JWT_PRIVATE_KEY_PATH = Join-Path $tempRoot "missing-private-key.pem"
    $result = Invoke-Validator "unreadable-private-key" $case
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch "ORYNX_AUTH_JWT_PRIVATE_KEY_PATH must identify a readable key file") {
        throw "Unreadable private key file was not rejected"
    }
    Write-Output "[PASS] rejects an unreadable persistent JWT key file"

    $dev = [ordered]@{
        POSTGRES_DB = "orynx"
        POSTGRES_USER = "orynx"
        POSTGRES_PASSWORD = "fixture-database-password"
        SPRING_DATASOURCE_USERNAME = "orynx"
        SPRING_DATASOURCE_PASSWORD = "fixture-database-password"
        NVIDIA_API_KEY = "fixture-nvidia-key"
        ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED = "true"
        ORYNX_CORS_ALLOWED_ORIGINS = "http://localhost:3000"
    }
    $result = Invoke-Validator "local-development" $dev $false
    if ($result.ExitCode -ne 0) { throw "Local development config regressed: $($result.Output)" }
    Write-Output "[PASS] local development works without legacy JWT_SECRET"

    $templatePath = Join-Path $tempRoot "canonical-placeholder.env"
    Set-Content -LiteralPath $templatePath -Value @"
POSTGRES_DB=replace_with_db
POSTGRES_USER=replace_with_user
POSTGRES_PASSWORD=replace_with_password
SPRING_DATASOURCE_USERNAME=replace_with_user
SPRING_DATASOURCE_PASSWORD=replace_with_password
NVIDIA_API_KEY=replace_with_nvidia_key
ORYNX_AUTH_JWT_ACTIVE_KEY_ID=replace_with_key_id
ORYNX_AUTH_JWT_PRIVATE_KEY_PATH=replace_with_key_path
ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false
ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED=false
ORYNX_JWT_LEGACY_HS256_ENABLED=false
ORYNX_INTERNAL_SERVICE_AUTH_TOKEN=replace_with_random_32_byte_or_longer_secret
ORYNX_SECRETS_MASTER_KEY=replace_with_master_key
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=replace_with_oauth_state
ORYNX_SECURITY_HSTS_ENABLED=true
ORYNX_AUTH_BOOTSTRAP_ENABLED=false
GOOGLE_OAUTH_CLIENT_ID=replace_with_client_id
GOOGLE_OAUTH_CLIENT_SECRET=replace_with_client_secret
GRAFANA_ADMIN_PASSWORD=replace_with_grafana_password
POSTGRES_MONITOR_PASSWORD=replace_with_monitor_password
"@
    $templateHashBefore = (Get-FileHash -LiteralPath $templatePath -Algorithm SHA256).Hash
    $templateArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $validator, "-File", $templatePath, "-Template", "-ObservabilityProfile")
    $templateOutput = (& "$PSHOME\powershell.exe" @templateArgs 2>&1 | Out-String)
    $templateExitCode = $LASTEXITCODE
    $templateHashAfter = (Get-FileHash -LiteralPath $templatePath -Algorithm SHA256).Hash
    if ($templateExitCode -ne 0 -or $templateOutput -notmatch "errors=0 warnings=0") {
        throw "Staging template validation failed: $templateOutput"
    }
    if ($templateHashBefore -ne $templateHashAfter -or $templateOutput -match "replace_with_") {
        throw "Staging template validation modified the file or exposed placeholder values"
    }
    $productionTemplateArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $validator, "-File", $templatePath, "-Production")
    $productionTemplateOutput = (& "$PSHOME\powershell.exe" @productionTemplateArgs 2>&1 | Out-String)
    if ($LASTEXITCODE -eq 0 -or $productionTemplateOutput -notmatch "\[FIX\]" -or $productionTemplateOutput -match "replace_with_") {
        throw "Staging template was accepted as production config or rejection was not safe"
    }
    Write-Output "[PASS] staging template validates without being accepted as production config"
}
finally {
    Remove-Item -LiteralPath $tempRoot -Recurse -Force
}
