# Shared helpers for the Hub build scripts. Dot-source this file: . (Join-Path $PSScriptRoot 'hub-build-common.ps1')
# No secrets live here. Signing passwords are handed to apksigner/keytool as env:NAME or file:PATH references only.

function Get-HubVersion([string]$Root) {
    $path = Join-Path $Root 'version.properties'
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing version source: $path" }
    $values = @(Get-Content -LiteralPath $path | Where-Object { $_ -match '^\s*versionName\s*=' })
    if ($values.Count -ne 1) { throw "version.properties must contain exactly one versionName line" }
    $name = ($values[0] -replace '^\s*versionName\s*=\s*','').Trim()
    # X.Y.Z, decimal, no leading zeros, Y/Z <= 99. Major is bounded so versionCode stays below Android's 2100000000 limit.
    if ($name -notmatch '^(0|[1-9][0-9]{0,4})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$') { throw "versionName '$name' must be X.Y.Z (no leading zeros, Y and Z <= 99)" }
    $major = [int]$Matches[1]; $minor = [int]$Matches[2]; $patch = [int]$Matches[3]
    if ($major -gt 20999) { throw "versionName '$name': major version too large" }
    $code = $major * 10000 + $minor * 100 + $patch
    if ($code -lt 1) { throw "versionName '$name' gives versionCode 0" }
    [pscustomobject]@{ Name = $name; Code = $code; Major = $major; Minor = $minor; Patch = $patch }
}

# Resolves the Hub signing key without ever reading the password into this process.
# Precedence: explicit parameter > environment variable > default.
#   keystore: -KeyStore > VRMODS_HUB_KEYSTORE > .local/hub-development.keystore
#   alias:    -KeyAlias > VRMODS_HUB_KEY_ALIAS > androiddebugkey
#   password: env var named by -PasswordEnv (VRMODS_HUB_KEYSTORE_PASS) > -PasswordFile > .local/hub-keystore.password
# Returns PasswordRef ('env:NAME' or 'file:PATH'), or $null when no source exists.
function Resolve-HubSigning([string]$Root, [string]$KeyStore = '', [string]$KeyAlias = '', [string]$PasswordEnv = 'VRMODS_HUB_KEYSTORE_PASS', [string]$PasswordFile = '') {
    $localDir = Join-Path $Root '.local'
    $defaultKeyStore = Join-Path $localDir 'hub-development.keystore'
    $defaultAlias = 'androiddebugkey'
    $explicitKeyStore = $true
    if (-not $KeyStore) { $KeyStore = $env:VRMODS_HUB_KEYSTORE }
    if (-not $KeyStore) { $KeyStore = $defaultKeyStore; $explicitKeyStore = $false }
    if (-not $KeyAlias) { $KeyAlias = $env:VRMODS_HUB_KEY_ALIAS }
    if (-not $KeyAlias) { $KeyAlias = $defaultAlias }
    $explicitPasswordFile = [bool]$PasswordFile
    if (-not $PasswordFile) { $PasswordFile = Join-Path $localDir 'hub-keystore.password' }
    $passwordRef = $null
    if ($PasswordEnv -and [Environment]::GetEnvironmentVariable($PasswordEnv)) {
        $passwordRef = 'env:' + $PasswordEnv
    } elseif ((Test-Path -LiteralPath $PasswordFile -PathType Leaf) -and (Get-Item -LiteralPath $PasswordFile).Length -gt 0) {
        $passwordRef = 'file:' + (Resolve-Path -LiteralPath $PasswordFile).ProviderPath
    } elseif ($explicitPasswordFile) {
        throw "Password file not found or empty: $PasswordFile"
    }
    $isDefault = ([IO.Path]::GetFullPath($KeyStore) -eq [IO.Path]::GetFullPath($defaultKeyStore)) -and ($KeyAlias -eq $defaultAlias)
    [pscustomobject]@{
        KeyStore = $KeyStore; KeyAlias = $KeyAlias; PasswordRef = $passwordRef
        PasswordFile = $PasswordFile; ExplicitKeyStore = $explicitKeyStore; IsDefaultKey = $isDefault
    }
}

# The pinned Hub release signer. Read from the catalog 'hub' object when present; $null otherwise.
function Get-HubPinnedSigner([string]$Root) {
    $catalog = Join-Path $Root 'app\src\main\assets\catalog.json'
    if (-not (Test-Path -LiteralPath $catalog)) { return $null }
    try { $json = [IO.File]::ReadAllText($catalog) | ConvertFrom-Json } catch { return $null }
    if ($json.PSObject.Properties.Name -contains 'hub' -and $json.hub.signerSha256) { return ([string]$json.hub.signerSha256).ToLowerInvariant() }
    return $null
}
