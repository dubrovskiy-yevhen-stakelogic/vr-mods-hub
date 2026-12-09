param(
    [string]$Sdk = 'C:\Dev\android-toolchain\sdk',
    [string]$JavaHome = $env:JAVA_HOME,
    # Also build the multi-APK game fixture sets (docs/GAME-BUILD-PACK.md) and the fake GitHub TLS certificate under work/.
    [switch]$GameFixtures,
    # Build only the game fixture sets and the TLS certificate; the checked-in fixture-*.apk assets stay untouched.
    [switch]$GameOnly
)
$ErrorActionPreference = 'Stop'
$testRoot = Split-Path -Parent $PSScriptRoot
if (-not $JavaHome) { $JavaHome = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source) }
if ($GameOnly) { $GameFixtures = $true }
$platform = Join-Path $Sdk 'platforms\android-35\android.jar'
$buildTools = Join-Path $Sdk 'build-tools\35.0.0'
$buildDir = Join-Path $testRoot ('work\fixture-build-' + [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))
$classes = Join-Path $buildDir 'classes'
$dex = Join-Path $buildDir 'dex'
$assets = Join-Path $PSScriptRoot 'device\assets'
$keytool = Join-Path $JavaHome 'bin\keytool.exe'
$apksigner = Join-Path $buildTools 'lib\apksigner.jar'
$utf8 = New-Object Text.UTF8Encoding($false)

# Hub development/release key: the password comes from env VRMODS_HUB_KEYSTORE_PASS or the git-ignored
# .local/hub-keystore.password file. It is never written to sources, arguments of this script, or output.
function Get-HubSigning {
    $store = if ($env:VRMODS_HUB_KEYSTORE) { $env:VRMODS_HUB_KEYSTORE } else { Join-Path $testRoot '.local\hub-development.keystore' }
    $alias = if ($env:VRMODS_HUB_KEY_ALIAS) { $env:VRMODS_HUB_KEY_ALIAS } else { 'androiddebugkey' }
    $passwordFile = Join-Path $testRoot '.local\hub-keystore.password'
    if ($env:VRMODS_HUB_KEYSTORE_PASS) { $signerPass = 'env:VRMODS_HUB_KEYSTORE_PASS'; $toolPass = @('-storepass:env','VRMODS_HUB_KEYSTORE_PASS') }
    elseif (Test-Path -LiteralPath $passwordFile) { $signerPass = 'file:' + $passwordFile; $toolPass = @('-storepass:file',$passwordFile) }
    else { throw 'Hub keystore password missing: set VRMODS_HUB_KEYSTORE_PASS or create .local/hub-keystore.password' }
    if (-not (Test-Path -LiteralPath $store)) { throw 'Build the main development APK first (Hub keystore missing)' }
    return [pscustomobject]@{ Store = $store; Alias = $alias; SignerPass = $signerPass; ToolPass = $toolPass }
}
function Run-FixtureTool([string]$Tool, [string[]]$ToolArgs) {
    # Tool chatter (keytool writes progress to stderr) goes to the host, never into function return values.
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { & $Tool @ToolArgs 2>&1 | ForEach-Object { Write-Host ([string]$_) } } finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed: $LASTEXITCODE" }
}
function Get-Sha256([string]$Path) { return (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant() }
function New-RandomPasswordFile([string]$Path) {
    $bytes = New-Object byte[] 24
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($bytes); $rng.Dispose()
    [IO.File]::WriteAllText($Path, ([Convert]::ToBase64String($bytes).Replace('+','A').Replace('/','B').Replace('=','')), $utf8)
}

New-Item -ItemType Directory -Force -Path $buildDir,$classes,$dex,$assets | Out-Null
Run-FixtureTool (Join-Path $JavaHome 'bin\javac.exe') @('--release','17','-encoding','UTF-8','-classpath',$platform,'-d',$classes,(Join-Path $PSScriptRoot 'fixture\java\org\vrmods\hub\fixture\FixtureActivity.java'))
$classesJar = Join-Path $buildDir 'fixture.jar'
Run-FixtureTool (Join-Path $JavaHome 'bin\jar.exe') @('cf',$classesJar,'-C',$classes,'.')
Run-FixtureTool (Join-Path $JavaHome 'bin\java.exe') @('-cp',(Join-Path $buildTools 'lib\d8.jar'),'com.android.tools.r8.D8','--lib',$platform,'--min-api','26','--output',$dex,$classesJar)
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Add-ZipFiles([string]$Apk, [hashtable]$Files) {
    # Files: zip entry name -> source file path. Also normalizes aapt2 backslash names (Windows) to '/'.
    $archive = [IO.Compression.ZipFile]::Open($Apk,[IO.Compression.ZipArchiveMode]::Update)
    try {
        foreach ($entry in @($archive.Entries | Where-Object { $_.FullName.Contains('\') })) {
            $normalized = $archive.CreateEntry($entry.FullName.Replace('\','/'),[IO.Compression.CompressionLevel]::Optimal)
            $inputStream = $entry.Open(); $outputStream = $normalized.Open()
            try { $inputStream.CopyTo($outputStream) } finally { $inputStream.Dispose(); $outputStream.Dispose() }
            $entry.Delete()
        }
        foreach ($name in @($Files.Keys | Sort-Object)) { [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,$Files[$name],$name,[IO.Compression.CompressionLevel]::Optimal) | Out-Null }
    }
    finally { $archive.Dispose() }
}

if (-not $GameOnly) {
    $hubSigning = Get-HubSigning
    $wrongKey = Join-Path $buildDir 'wrong-fixture.keystore'
    $wrongPass = Join-Path $buildDir 'wrong-fixture.password'
    New-RandomPasswordFile $wrongPass
    Run-FixtureTool $keytool @('-genkeypair','-keystore',$wrongKey,'-storetype','PKCS12','-storepass:file',$wrongPass,'-alias','androiddebugkey','-dname','CN=Deliberately Wrong Hub Fixture Key','-keyalg','RSA','-keysize','2048','-validity','1000')
    function Build-Fixture([string]$Name, [int]$Code, [string]$Version, [string]$Key, [string]$Alias, [string]$Pass, [bool]$Split = $false) {
        $dir = Join-Path $buildDir $Name
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $manifest = Join-Path $dir 'AndroidManifest.xml'
        if ($Split) {
            $xml = '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.vrmods.hub.fixture" split="config.hubtest" android:isFeatureSplit="false"><application android:hasCode="false" /></manifest>'
        } else {
            $xml = '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.vrmods.hub.fixture"><application android:label="Hub Installer Fixture" android:debuggable="true" android:allowBackup="false"><activity android:name="org.vrmods.hub.fixture.FixtureActivity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>'
        }
        [IO.File]::WriteAllText($manifest,$xml,$utf8)
        $unsigned = Join-Path $dir 'unsigned.apk'
        $linkArgs = @('link','-o',$unsigned,'--manifest',$manifest,'-I',$platform,'--min-sdk-version','26','--target-sdk-version','35','--version-code',([string]$Code),'--version-name',$Version)
        if (-not $Split) {
            $assetRoot = Join-Path $dir 'assets'
            $revisionDir = Join-Path $assetRoot 'rdrvr'
            New-Item -ItemType Directory -Force -Path $revisionDir | Out-Null
            $revision = [ordered]@{schemaVersion=1;packageName='org.vrmods.hub.fixture';versionCode=$Code;modVersion=('fixture-'+$Version);buildId=$Name;engineSha256=('0'*64);fixture=$true}
            [IO.File]::WriteAllText((Join-Path $revisionDir 'build.json'),($revision | ConvertTo-Json -Compress),$utf8)
            $linkArgs += @('-A',$assetRoot)
        }
        Run-FixtureTool (Join-Path $buildTools 'aapt2.exe') $linkArgs
        if (-not $Split) {
            $dexFiles = @{}
            Get-ChildItem -LiteralPath $dex -Filter '*.dex' | ForEach-Object { $dexFiles[$_.Name] = $_.FullName }
            Add-ZipFiles $unsigned $dexFiles
        }
        $aligned = Join-Path $dir 'aligned.apk'
        Run-FixtureTool (Join-Path $buildTools 'zipalign.exe') @('-f','-p','4',$unsigned,$aligned)
        $output = Join-Path $assets ($Name+'.apk')
        Run-FixtureTool (Join-Path $JavaHome 'bin\java.exe') @('-jar',$apksigner,'sign','--ks',$Key,'--ks-key-alias',$Alias,'--ks-pass',$Pass,'--out',$output,$aligned)
        Run-FixtureTool (Join-Path $JavaHome 'bin\java.exe') @('-jar',$apksigner,'verify',$output)
        Write-Output "Fixture built: $output"
    }
    Build-Fixture 'fixture-v1' 1 '1.0' $hubSigning.Store $hubSigning.Alias $hubSigning.SignerPass
    Build-Fixture 'fixture-v2' 2 '2.0' $hubSigning.Store $hubSigning.Alias $hubSigning.SignerPass
    Build-Fixture 'fixture-wrong-signer' 3 '3.0' $wrongKey 'androiddebugkey' ('file:' + $wrongPass)
    Build-Fixture 'fixture-personal' 2 '2.1' $hubSigning.Store $hubSigning.Alias $hubSigning.SignerPass
    Build-Fixture 'fixture-config' 2 '2.0' $hubSigning.Store $hubSigning.Alias $hubSigning.SignerPass $true
}

if (-not $GameFixtures) { return }

# ---------------------------------------------------------------------------------------------------------------
# Game fixture sets: the disposable package org.vrmods.hub.fixture shaped like the RDR install
# (base + split_data0 + split_game0). Never a real game package. Keys A/B/C are throwaway fixture keys kept in
# work/game-fixtures/keys (git-ignored) so repeated builds keep the same signers on the headset.
#   stock-v1 / stock-v2  key A ("stock"), v1+v2+v3 signed, no build.json. apksigner drops a stamp-cert-sha256
#                        entry without a stamp signer, so the stamp drop rule is covered by the PC tests only.
#   foreign-v1           key B ("foreign mod"), base with assets/rdrvr/build.json
#   hub-v1               key C ("Hub key"), base with build.json + assets/vrmods-hub/revision.json, splits re-signed
#   hub-v2               key C, base only, same versionCode, newer modVersion (key-update / inherit test)
# ---------------------------------------------------------------------------------------------------------------
$gameRoot = Join-Path $testRoot 'work\game-fixtures'
$keyDir = Join-Path $gameRoot 'keys'
New-Item -ItemType Directory -Force -Path $keyDir | Out-Null
$keyPass = Join-Path $keyDir 'fixture-keys.password'
if (-not (Test-Path -LiteralPath $keyPass)) { New-RandomPasswordFile $keyPass }
$keys = [ordered]@{ A = 'CN=Hub Game Fixture Stock Key A'; B = 'CN=Hub Game Fixture Foreign Mod Key B'; C = 'CN=Hub Game Fixture Hub Key C' }
$certs = [ordered]@{}
foreach ($letter in $keys.Keys) {
    $store = Join-Path $keyDir ("fixture-key-$letter.p12")
    if (-not (Test-Path -LiteralPath $store)) {
        Run-FixtureTool $keytool @('-genkeypair','-keystore',$store,'-storetype','PKCS12','-storepass:file',$keyPass,'-alias','fixture','-dname',$keys[$letter],'-keyalg','RSA','-keysize','2048','-validity','3650')
    }
    $der = Join-Path $keyDir ("fixture-key-$letter.der")
    Run-FixtureTool $keytool @('-exportcert','-keystore',$store,'-storetype','PKCS12','-storepass:file',$keyPass,'-alias','fixture','-file',$der)
    $certs[$letter] = Get-Sha256 $der
}

$stamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
$setRoot = Join-Path $gameRoot $stamp
$package = 'org.vrmods.hub.fixture'
$gameCode = 5
$gameDexFiles = @{}
Get-ChildItem -LiteralPath $dex -Filter '*.dex' | ForEach-Object { $gameDexFiles[$_.Name] = $_.FullName }

function New-DeterministicFile([string]$Path, [string]$Seed, [int]$Size) {
    $sha = [Security.Cryptography.SHA256]::Create()
    $out = New-Object byte[] $Size; $block = $sha.ComputeHash([Text.Encoding]::ASCII.GetBytes($Seed)); $at = 0; $n = 0
    while ($at -lt $Size) {
        $block = $sha.ComputeHash([byte[]]($block + [BitConverter]::GetBytes($n))); $n++
        $count = [Math]::Min($block.Length, $Size - $at); [Array]::Copy($block, 0, $out, $at, $count); $at += $count
    }
    $sha.Dispose(); [IO.File]::WriteAllBytes($Path, $out)
}
function Build-GameApk([string]$Set, [string]$Split, [int]$Code, [string]$VersionName, [string]$KeyLetter, [hashtable]$Assets, [bool]$V1) {
    $dir = Join-Path $buildDir ("game-$Set-$Split")
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $manifest = Join-Path $dir 'AndroidManifest.xml'
    if ($Split -eq 'base') {
        $xml = '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + $package + '"><application android:label="Hub Game Fixture" android:debuggable="true" android:allowBackup="false"><activity android:name="org.vrmods.hub.fixture.FixtureActivity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>'
    } else {
        $xml = '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + $package + '" split="' + $Split + '" android:isFeatureSplit="false"><application android:hasCode="false" /></manifest>'
    }
    [IO.File]::WriteAllText($manifest,$xml,$utf8)
    $unsigned = Join-Path $dir 'unsigned.apk'
    Run-FixtureTool (Join-Path $buildTools 'aapt2.exe') @('link','-o',$unsigned,'--manifest',$manifest,'-I',$platform,'--min-sdk-version','26','--target-sdk-version','35','--version-code',([string]$Code),'--version-name',$VersionName)
    $files = @{}
    if ($Split -eq 'base') { foreach ($k in $gameDexFiles.Keys) { $files[$k] = $gameDexFiles[$k] } }
    foreach ($k in $Assets.Keys) { $files[$k] = $Assets[$k] }
    Add-ZipFiles $unsigned $files
    $aligned = Join-Path $dir 'aligned.apk'
    Run-FixtureTool (Join-Path $buildTools 'zipalign.exe') @('-f','-p','4',$unsigned,$aligned)
    $outDir = Join-Path $setRoot ("assets\game-fixtures\$Set")
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    $name = if ($Split -eq 'base') { 'base.apk' } else { "split_$Split.apk" }
    $output = Join-Path $outDir $name
    $signArgs = @('-jar',$apksigner,'sign','--ks',(Join-Path $keyDir ("fixture-key-$KeyLetter.p12")),'--ks-key-alias','fixture','--ks-pass',('file:' + $keyPass),'--min-sdk-version','26','--v2-signing-enabled','true','--v3-signing-enabled','true','--v4-signing-enabled','false')
    $signArgs += @('--v1-signing-enabled', $(if ($V1) { 'true' } else { 'false' }))
    Run-FixtureTool (Join-Path $JavaHome 'bin\java.exe') ($signArgs + @('--out',$output,$aligned))
    Run-FixtureTool (Join-Path $JavaHome 'bin\java.exe') @('-jar',$apksigner,'verify','--min-sdk-version','26',$output)
    $idsig = $output + '.idsig'; if (Test-Path -LiteralPath $idsig) { Remove-Item -LiteralPath $idsig -Force }
    return [ordered]@{ file = $name; split = $Split; size = (Get-Item -LiteralPath $output).Length; sha256 = (Get-Sha256 $output) }
}
function Write-BuildJson([string]$Path, [string]$ModVersion, [string]$BuildId, [int]$Code) {
    # Same keys as the kit build.json the Hub reads (create-mod-pack.mjs rdr1 check); written as canonical JSON.
    $json = '{"buildId":"' + $BuildId + '","engineSha256":"' + ('0' * 64) + '","modVersion":"' + $ModVersion + '","package":"' + $package + '","versionCode":' + $Code + '}' + "`n"
    [IO.File]::WriteAllText($Path, $json, $utf8)
}
function Write-Revision([string]$Path, [string]$ModVersion, [string]$BuildId, [long]$Sequence) {
    # Schema-1 revision contract (docs/MOD-PACK-PUBLISHING.md), canonical key order.
    $json = '{"baseVersionCode":' + $gameCode + ',"buildId":"' + $BuildId + '","engineSha256":"' + ('0' * 64) + '","modId":"rdr1","modVersion":"' + $ModVersion + '","packageName":"' + $package + '","schemaVersion":1,"sequence":' + $Sequence + '}' + "`n"
    [IO.File]::WriteAllText($Path, $json, $utf8)
}
$payloadDir = Join-Path $buildDir 'game-payload'
New-Item -ItemType Directory -Force -Path $payloadDir | Out-Null
$data0 = Join-Path $payloadDir 'data0.bin'; New-DeterministicFile $data0 'hub-game-fixture-data0' 65536
$game0 = Join-Path $payloadDir 'game0.bin'; New-DeterministicFile $game0 'hub-game-fixture-game0' 131072
$splitAssets = @{ data0 = @{ 'assets/fixture/data0.bin' = $data0 }; game0 = @{ 'assets/fixture/game0.bin' = $game0 } }
$foreignBuild = Join-Path $payloadDir 'build-foreign.json'; Write-BuildJson $foreignBuild '0.1.0-fixture-foreign' ('b' * 64) $gameCode
$hub1Build = Join-Path $payloadDir 'build-hub1.json'; Write-BuildJson $hub1Build '0.3.0-fixture' ('c' * 64) $gameCode
$hub2Build = Join-Path $payloadDir 'build-hub2.json'; Write-BuildJson $hub2Build '0.3.1-hubtest' ('d' * 64) $gameCode
$hub1Revision = Join-Path $payloadDir 'revision-hub1.json'
Write-Revision $hub1Revision '0.3.0-fixture' ('c' * 64) 1
$hub2Revision = Join-Path $payloadDir 'revision-hub2.json'
Write-Revision $hub2Revision '0.3.1-hubtest' ('d' * 64) 2

$sets = [ordered]@{
    'stock-v1'   = @{ key = 'A'; code = $gameCode;     name = 'stock-1.0'; base = @{}; splits = $true; v1 = $true; modVersion = '' }
    'stock-v2'   = @{ key = 'A'; code = $gameCode + 1; name = 'stock-2.0'; base = @{}; splits = $true; v1 = $true; modVersion = '' }
    'foreign-v1' = @{ key = 'B'; code = $gameCode;     name = 'stock-1.0'; base = @{ 'assets/rdrvr/build.json' = $foreignBuild }; splits = $true; v1 = $false; modVersion = '0.1.0-fixture-foreign' }
    'hub-v1'     = @{ key = 'C'; code = $gameCode;     name = 'stock-1.0'; base = @{ 'assets/rdrvr/build.json' = $hub1Build; 'assets/vrmods-hub/revision.json' = $hub1Revision }; splits = $true; v1 = $false; modVersion = '0.3.0-fixture' }
    'hub-v2'     = @{ key = 'C'; code = $gameCode;     name = 'stock-1.0'; base = @{ 'assets/rdrvr/build.json' = $hub2Build; 'assets/vrmods-hub/revision.json' = $hub2Revision }; splits = $false; v1 = $false; modVersion = '0.3.1-hubtest' }
}
$description = [ordered]@{ formatVersion = 1; packageName = $package; splits = @('data0','game0'); signers = $certs; sets = [ordered]@{} }
foreach ($setName in $sets.Keys) {
    $set = $sets[$setName]
    $apks = @()
    $apks += ,(Build-GameApk $setName 'base' $set.code $set.name $set.key $set.base $set.v1)
    if ($set.splits) { foreach ($split in @('data0','game0')) { $apks += ,(Build-GameApk $setName $split $set.code $set.name $set.key $splitAssets[$split] $set.v1) } }
    $description.sets[$setName] = [ordered]@{ key = $set.key; signerSha256 = $certs[$set.key]; versionCode = $set.code; modVersion = $set.modVersion; apks = $apks }
}
[IO.File]::WriteAllText((Join-Path $setRoot 'assets\game-fixtures\fixtures.json'), ($description | ConvertTo-Json -Depth 8), $utf8)

# Fake GitHub TLS certificate (tests/fake-github.mjs). Throwaway, localhost only; reused across builds.
$tlsDir = Join-Path $testRoot 'work\fake-github'
New-Item -ItemType Directory -Force -Path $tlsDir | Out-Null
$tlsStore = Join-Path $tlsDir 'tls.p12'
$tlsPass = Join-Path $tlsDir 'tls.password'
if (-not (Test-Path -LiteralPath $tlsStore)) {
    New-RandomPasswordFile $tlsPass
    Run-FixtureTool $keytool @('-genkeypair','-keystore',$tlsStore,'-storetype','PKCS12','-storepass:file',$tlsPass,'-alias','fake-github','-dname','CN=127.0.0.1, O=VR Mods Hub test only','-ext','SAN=ip:127.0.0.1,dns:localhost','-keyalg','RSA','-keysize','2048','-validity','825')
}
$tlsAssets = Join-Path $tlsDir 'assets'
New-Item -ItemType Directory -Force -Path $tlsAssets | Out-Null
Run-FixtureTool $keytool @('-exportcert','-rfc','-keystore',$tlsStore,'-storetype','PKCS12','-storepass:file',$tlsPass,'-alias','fake-github','-file',(Join-Path $tlsAssets 'fake-github-cert.pem'))

$current = Join-Path $gameRoot 'current'
if (Test-Path -LiteralPath $current) { Remove-Item -LiteralPath $current -Recurse -Force }
Copy-Item -LiteralPath $setRoot -Destination $current -Recurse
Write-Output "Game fixtures built: $current (signers A=$($certs.A.Substring(0,8)) B=$($certs.B.Substring(0,8)) C=$($certs.C.Substring(0,8)))"
Write-Output "Fake GitHub certificate: $(Join-Path $tlsAssets 'fake-github-cert.pem')"
