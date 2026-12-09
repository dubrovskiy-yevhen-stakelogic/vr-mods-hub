param(
    [string]$Serial = '',
    [string]$Sdk = 'C:\Dev\android-toolchain\sdk',
    [string]$JavaHome = $env:JAVA_HOME,
    [switch]$Run,
    [switch]$UiOnly,
    [switch]$LocalesOnly,
    [switch]$InstallOnly,
    [switch]$CryptoOnly,
    [switch]$ManualConfirm,
    [switch]$BoostLiveOnly,
    [switch]$CleanupOnly,
    [switch]$KeepFixture,
    # Game-build modes (docs/GAME-BUILD-PACK.md). The fixture-* modes
    # use the disposable org.vrmods.hub.fixture only. rdr-* modes change the real game and need -ConfirmRealGame.
    [ValidateSet('','fixture-game','fixture-shell','fixture-firstinstall','fixture-keyupdate','fixture-migrate','fixture-uninstall-keep-probe','fixture-resume','fixture-game-cleanup','rdr-probe','rdr-firstinstall','rdr-migrate','rdr-migrate-finish','rdr-migrate-folder','rdr-keyupdate','rdr-resume','hub-selfupdate')]
    [string]$GameMode = '',
    [string]$PayloadDir = '',        # directory holding the signed VRMods-rdr1-<ver>-<pkg>-<variant>.vrmod (local staging, never published)
    [string]$SelfUpdateDir = '',     # directory holding exactly one VR-Mods-Hub-X.Y.Z.apk
    [string]$ConfirmRealGame = '',   # typed confirmation: must be com.rockstargames.rdr for rdr-* modes that change the game
    [switch]$Prompts,                # real-flow variant: keep system dialogs (user taps them); no adopted identity
    [long]$ExportAfterMs = -1,
    [string]$HubKeySha256 = '',
    [string]$RunId = '',
    [string]$Until = '',
    [int]$FakeGithubPort = 18443,
    [string]$Node = 'node',
    [switch]$RedirectAssets,
    [long]$DropOnceAfter = -1,
    [switch]$SkipSplitHashes,
    [switch]$RequireExport,          # rdr-migrate-finish after a SECOND game start: save-export must equal the backup
    # Opt-in host stand-ins for the player (test seams; prompts off only). -HostUninstall: "pm uninstall" once when the job
    # waits USER_CONFIRM for an uninstall (Quest still asks although DELETE_PACKAGES is adopted); never for installs.
    # -HostGameStart: am start of the game's launcher when the job waits GAME_FIRST_START / GAME_START_IMPORT, wait up
    # to 90 s, am force-stop, nudge the job. rdr-migrate with -HostGameStart runs to DONE (-Until SAVES_RESTORED stops early).
    [switch]$HostUninstall,
    [switch]$HostGameStart
)
$ErrorActionPreference = 'Stop'
if ($Run -and [string]::IsNullOrWhiteSpace($Serial)) { throw 'Pass -Serial explicitly when using -Run. No device is selected by default.' }
if (([int][bool]$UiOnly + [int][bool]$LocalesOnly + [int][bool]$InstallOnly + [int][bool]$CryptoOnly + [int][bool]$BoostLiveOnly + [int][bool]$CleanupOnly + [int][bool]$GameMode) -gt 1) { throw 'Choose one smoke mode' }
$realGameModes = @('rdr-firstinstall','rdr-migrate','rdr-migrate-finish','rdr-keyupdate','rdr-resume')
$rdrPackage = 'com.rockstargames.rdr'
if ($realGameModes -contains $GameMode -and $ConfirmRealGame -ne $rdrPackage) {
    throw "$GameMode changes the real game. Get the user's explicit OK, then pass -ConfirmRealGame $rdrPackage"
}
if ($HostUninstall -and ($Prompts -or @('rdr-firstinstall','rdr-migrate','rdr-resume') -notcontains $GameMode)) { throw '-HostUninstall needs prompts off and -GameMode rdr-firstinstall, rdr-migrate or rdr-resume' }
if ($HostGameStart -and @('rdr-migrate','rdr-migrate-finish','rdr-resume') -notcontains $GameMode) { throw '-HostGameStart needs -GameMode rdr-migrate, rdr-migrate-finish or rdr-resume' }
$testRoot = Split-Path -Parent $PSScriptRoot
if (-not $JavaHome) { $JavaHome = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source) }
$buildTools = Join-Path $Sdk 'build-tools\35.0.0'
$platform = Join-Path $Sdk 'platforms\android-35\android.jar'
$adb = Join-Path $Sdk 'platform-tools\adb.exe'
$apksigner = Join-Path $buildTools 'lib\apksigner.jar'
$targetClasses = Get-ChildItem -LiteralPath (Join-Path $testRoot 'work') -Filter 'classes.jar' -Recurse | Where-Object { $_.Directory.Name -like 'build-*' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $targetClasses) { throw 'Build the main APK first with tools/build.ps1' }
# Hub development/release key: password from env VRMODS_HUB_KEYSTORE_PASS or git-ignored .local/hub-keystore.password.
$key = if ($env:VRMODS_HUB_KEYSTORE) { $env:VRMODS_HUB_KEYSTORE } else { Join-Path $testRoot '.local\hub-development.keystore' }
$keyAlias = if ($env:VRMODS_HUB_KEY_ALIAS) { $env:VRMODS_HUB_KEY_ALIAS } else { 'androiddebugkey' }
if (-not (Test-Path -LiteralPath $key)) { throw 'Main APK development signing key is missing' }
$keyPasswordFile = Join-Path $testRoot '.local\hub-keystore.password'
if ($env:VRMODS_HUB_KEYSTORE_PASS) { $signerPass = 'env:VRMODS_HUB_KEYSTORE_PASS'; $srcStorePass = @('-srcstorepass:env','VRMODS_HUB_KEYSTORE_PASS') }
elseif (Test-Path -LiteralPath $keyPasswordFile) { $signerPass = 'file:' + $keyPasswordFile; $srcStorePass = @('-srcstorepass:file',$keyPasswordFile) }
else { throw 'Hub keystore password missing: set VRMODS_HUB_KEYSTORE_PASS or create .local/hub-keystore.password' }
$outputDir = Join-Path $testRoot ('work\device-smoke\' + [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))
$classes = Join-Path $outputDir 'classes'
$dex = Join-Path $outputDir 'dex'
New-Item -ItemType Directory -Force -Path $outputDir,$classes,$dex | Out-Null
function Invoke-Checked([string]$Tool, [string[]]$ToolArgs) {
    # Tool output (stdout and stderr notes) goes to the host so helper functions return only their own values.
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { & $Tool @ToolArgs 2>&1 | ForEach-Object { Write-Host ([string]$_) } } finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed with exit code $LASTEXITCODE" }
}
$unsigned = Join-Path $outputDir 'smoke-unsigned.apk'
$fixtureAssets = Join-Path $PSScriptRoot 'device\assets'
$gameFixtureAssets = Join-Path $testRoot 'work\game-fixtures\current\assets'
$fakeGithubDir = Join-Path $testRoot 'work\fake-github'
$fakeGithubAssets = Join-Path $fakeGithubDir 'assets'
if ($InstallOnly -and -not (Test-Path -LiteralPath (Join-Path $fixtureAssets 'fixture-v2.apk'))) { & (Join-Path $PSScriptRoot 'build-install-fixtures.ps1') -Sdk $Sdk -JavaHome $JavaHome }
if ($GameMode -and (-not (Test-Path -LiteralPath (Join-Path $gameFixtureAssets 'game-fixtures\fixtures.json')) -or -not (Test-Path -LiteralPath (Join-Path $fakeGithubAssets 'fake-github-cert.pem')))) {
    & (Join-Path $PSScriptRoot 'build-install-fixtures.ps1') -Sdk $Sdk -JavaHome $JavaHome -GameOnly
}
$linkArgs = @('link','-o',$unsigned,'--manifest',(Join-Path $PSScriptRoot 'device\AndroidManifest.xml'),'-I',$platform,'--version-code','1','--version-name','0.1.0')
$cryptoAssets = Join-Path $outputDir 'private-crypto-assets'
try {
if ($CryptoOnly) {
    New-Item -ItemType Directory -Force -Path $cryptoAssets | Out-Null
    Copy-Item -LiteralPath (Join-Path $fixtureAssets 'fixture-v2.apk'),(Join-Path $fixtureAssets 'fixture-update.vrmod') -Destination $cryptoAssets
    # Throwaway per-run password for the temporary key copies; PersonalCryptoSmoke reads it from the asset.
    $cryptoPass = Join-Path $cryptoAssets 'crypto-fixture.password'
    $randomBytes = New-Object byte[] 18; $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($randomBytes); $rng.Dispose()
    [IO.File]::WriteAllText($cryptoPass, ([Convert]::ToBase64String($randomBytes).Replace('+','A').Replace('/','B').Replace('=','')), (New-Object Text.UTF8Encoding($false)))
    foreach ($kind in @('JKS','PKCS12')) {
        $extension = if ($kind -eq 'JKS') { 'jks' } else { 'p12' }
        Invoke-Checked (Join-Path $JavaHome 'bin\keytool.exe') (@('-importkeystore','-noprompt','-srckeystore',$key) + $srcStorePass + @('-srcalias',$keyAlias,'-destkeystore',(Join-Path $cryptoAssets ('crypto-fixture.'+$extension)),'-deststoretype',$kind,'-deststorepass:file',$cryptoPass,'-destkeypass:file',$cryptoPass))
    }
    $linkArgs += @('-A',$cryptoAssets)
} elseif (Test-Path -LiteralPath $fixtureAssets) { $linkArgs += @('-A',$fixtureAssets) }
if ($GameMode) {
    # Game fixture sets and the public fake-GitHub test certificate (both generated under work/, git-ignored).
    $linkArgs += @('-A',$gameFixtureAssets,'-A',$fakeGithubAssets)
}
Invoke-Checked (Join-Path $buildTools 'aapt2.exe') $linkArgs
}
finally {
    # Private development key is embedded only in this local instrumentation APK; never in source assets or the main app.
    if ($CryptoOnly -and (Test-Path -LiteralPath $cryptoAssets)) { Get-ChildItem -LiteralPath $cryptoAssets -File | Remove-Item -Force }
}
$sources = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'device\java') -Filter '*.java' -Recurse | Select-Object -ExpandProperty FullName)
$libraries = @(Get-ChildItem -LiteralPath (Join-Path $testRoot 'app\libs') -Filter '*.jar' | Select-Object -ExpandProperty FullName)
$compilePath = (@($platform,$targetClasses.FullName) + $libraries) -join ';'
Invoke-Checked (Join-Path $JavaHome 'bin\javac.exe') (@('--release','17','-encoding','UTF-8','-cp',$compilePath,'-d',$classes) + $sources)
$classesJar = Join-Path $outputDir 'smoke-classes.jar'
Invoke-Checked (Join-Path $JavaHome 'bin\jar.exe') @('cf',$classesJar,'-C',$classes,'.')
$d8Args = @('-cp',(Join-Path $buildTools 'lib\d8.jar'),'com.android.tools.r8.D8','--lib',$platform,'--classpath',$targetClasses.FullName,'--min-api','26','--output',$dex)
foreach ($library in $libraries) { $d8Args += @('--classpath',$library) }
Invoke-Checked (Join-Path $JavaHome 'bin\java.exe') ($d8Args + @($classesJar))
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apk = [IO.Compression.ZipFile]::Open($unsigned,[IO.Compression.ZipArchiveMode]::Update)
try {
    # aapt2 on Windows stores nested asset names with '\'; AssetManager needs '/' (game-fixtures/<set>/<apk>).
    foreach ($entry in @($apk.Entries | Where-Object { $_.FullName.Contains('\') })) {
        $normalized = $apk.CreateEntry($entry.FullName.Replace('\','/'),[IO.Compression.CompressionLevel]::Optimal)
        $inputStream = $entry.Open(); $outputStream = $normalized.Open()
        try { $inputStream.CopyTo($outputStream) } finally { $inputStream.Dispose(); $outputStream.Dispose() }
        $entry.Delete()
    }
    Get-ChildItem -LiteralPath $dex -Filter '*.dex' | ForEach-Object {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($apk,$_.FullName,$_.Name,[IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally { $apk.Dispose() }
$aligned = Join-Path $outputDir 'smoke-aligned.apk'
Invoke-Checked (Join-Path $buildTools 'zipalign.exe') @('-f','-p','4',$unsigned,$aligned)
$signed = Join-Path $outputDir 'VR-Mods-Hub-Smoke.apk'
Invoke-Checked (Join-Path $JavaHome 'bin\java.exe') @('-jar',$apksigner,'sign','--ks',$key,'--ks-key-alias',$keyAlias,'--ks-pass',$signerPass,'--out',$signed,$aligned)
Invoke-Checked (Join-Path $JavaHome 'bin\java.exe') @('-jar',$apksigner,'verify',$signed)
Write-Output "Built smoke APK: $signed"
if (-not $Run) { Write-Output 'Build only. Pass -Run after the main Hub APK is installed and the headset is ready.'; return }

$targetPath = & $adb -s $Serial shell pm path org.vrmods.hub
if ($LASTEXITCODE -ne 0 -or -not ($targetPath -match '^package:')) { throw 'Main Hub APK is not installed on the selected Quest' }
# Only the smoke package and optional disposable org.vrmods.hub.fixture are installed. Never a real game,
# except the rdr-* game modes, which run only with -ConfirmRealGame and exclude the RDR package from the guard below.
$packages = @('com.miamivr.quest','com.rockstargames.gtasa','io.github.hpvr.quest','io.github.gt2pc.quest','com.rrjb.vr','com.rockstargames.rdr','com.netflix.NGP.Kamo','com.sf2.vr')
$guardedPackages = if ($realGameModes -contains $GameMode) { @($packages | Where-Object { $_ -ne $rdrPackage }) } else { $packages }
function Read-GameVersions {
    $versions = [ordered]@{}
    foreach ($packageName in $guardedPackages) {
        $dump = & $adb -s $Serial shell dumpsys package $packageName
        if ($LASTEXITCODE -ne 0) { throw "Package query failed: $packageName" }
        $versions[$packageName] = @($dump | Select-String -Pattern '^\s*(versionCode=|versionName=|codePath=)' | ForEach-Object { $_.Line.Trim() })
    }
    return ($versions | ConvertTo-Json -Depth 4)
}

# ---- game-build helpers ---------------------------------------------------------------------------------------
$hostChecks = [System.Collections.Generic.List[object]]::new()
function Assert-Host([bool]$Condition, [string]$Description) {
    $hostChecks.Add([ordered]@{ passed = $Condition; description = $Description })
    Write-Host ("HOST " + $(if ($Condition) { 'ok   ' } else { 'FAIL ' }) + $Description)
    if (-not $Condition) { throw "Host check failed: $Description" }
}
function Invoke-Adb([string[]]$AdbArgs) {
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $text = (& $adb -s $Serial @AdbArgs 2>&1 | ForEach-Object { [string]$_ }) -join "`n" } finally { $ErrorActionPreference = $previous }
    return $text
}
function Invoke-GameInstrument([string]$Runner, [string]$Mode, [hashtable]$Extras, [switch]$AllowProcessReplace) {
    $instrumentArgs = @('-s',$Serial,'shell','am','instrument','-w','-r','-e','mode',$Mode)
    foreach ($name in @($Extras.Keys | Sort-Object)) { if ("$($Extras[$name])" -ne '') { $instrumentArgs += @('-e',$name,[string]$Extras[$name]) } }
    $runOutput = [System.Collections.Generic.List[string]]::new()
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { & $adb @instrumentArgs ('org.vrmods.hub.smoke/org.vrmods.hub.smoke.' + $Runner) 2>&1 | ForEach-Object { $runOutput.Add([string]$_); Write-Host ([string]$_) } }
    finally { $ErrorActionPreference = $previous }
    $exitCode = $LASTEXITCODE
    $runText = ($runOutput | Out-String)
    [IO.File]::WriteAllText((Join-Path $outputDir ($Mode+'.txt')), $runText)
    foreach ($suffix in @('','-before','-after','-journal','-facts')) {
        $remote = '/sdcard/Android/data/org.vrmods.hub/files/smoke/' + $Mode + $suffix + '.json'
        $null = Invoke-Adb @('pull',$remote,(Join-Path $outputDir ($Mode+$suffix+'.json')))
    }
    $reportFile = Join-Path $outputDir ($Mode+'.json')
    $report = if (Test-Path -LiteralPath $reportFile) { Get-Content -Raw -LiteralPath $reportFile | ConvertFrom-Json } else { $null }
    $passed = ($exitCode -eq 0 -and $runText -match 'INSTRUMENTATION_RESULT: passed=true')
    if (-not $passed -and $AllowProcessReplace -and $report -and $report.provisional -and $report.stage -eq 'commit-requested') {
        Write-Host "$Mode ended while the Hub process was being replaced (expected for a self-update); verifying from the host"
        return $report
    }
    if (-not $passed) { throw "Device smoke failed in $Mode mode; see $outputDir" }
    return $report
}
function Get-HashList([string]$Text) {
    return @(($Text -split "`n") | ForEach-Object { $_.Trim() } | Where-Object { $_ -match '^[0-9a-f]{64}\s' } | ForEach-Object { $_.Substring(0,64) } | Sort-Object)
}
function Get-PmPaths([string]$PackageName) {
    return @((Invoke-Adb @('shell','pm','path',$PackageName)) -split "`n" | Where-Object { $_ -match '^package:' } | ForEach-Object { $_.Substring(8).Trim() } | Sort-Object)
}
function Get-DumpsysValue([string]$Dump, [string]$Name) {
    $match = [regex]::Match($Dump, '(?m)^\s*' + [regex]::Escape($Name) + '=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d|\S+)')  # a timestamp keeps its time, other values stop at the space
    if ($match.Success) { return $match.Groups[1].Value } else { return '' }
}
function Get-RemoteBuildJson([string]$BasePath) {
    $text = Invoke-Adb @('shell','unzip','-p',$BasePath,'assets/rdrvr/build.json')
    try { return ($text | ConvertFrom-Json) } catch { return $null }
}
function Start-FakeGithub([string]$Repo, [string]$Dir) {
    if (-not (Test-Path -LiteralPath $Dir)) { throw "Release asset directory missing: $Dir" }
    $tlsStore = Join-Path $fakeGithubDir 'tls.p12'; $tlsPass = Join-Path $fakeGithubDir 'tls.password'
    $log = Join-Path $outputDir 'fake-github-requests.jsonl'
    $stdout = Join-Path $outputDir 'fake-github.out.txt'; $stderr = Join-Path $outputDir 'fake-github.err.txt'
    $nodeArgs = @((Join-Path $PSScriptRoot 'fake-github.mjs'),'--port',[string]$FakeGithubPort,'--pfx',$tlsStore,'--pfx-pass-file',$tlsPass,'--repo',($Repo + '=' + $Dir),'--log',$log)
    if ($RedirectAssets) { $nodeArgs += '--redirect-assets' }
    if ($DropOnceAfter -ge 0) { $nodeArgs += @('--drop-once-after',[string]$DropOnceAfter) }
    $quoted = @($nodeArgs | ForEach-Object { '"' + $_ + '"' })
    $process = Start-Process -FilePath $Node -ArgumentList $quoted -PassThru -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $deadline = (Get-Date).AddSeconds(20)
    while ((Get-Date) -lt $deadline) {
        if ($process.HasExited) { throw ("fake-github exited: " + (Get-Content -Raw -LiteralPath $stderr -ErrorAction SilentlyContinue)) }
        if ((Test-Path -LiteralPath $stdout) -and ((Get-Content -Raw -LiteralPath $stdout) -match 'fake GitHub listening')) { break }
        Start-Sleep -Milliseconds 300
    }
    if (-not ((Get-Content -Raw -LiteralPath $stdout -ErrorAction SilentlyContinue) -match 'fake GitHub listening')) { Stop-Process -Id $process.Id -Force; throw 'fake-github did not start' }
    Get-Content -LiteralPath $stdout | ForEach-Object { Write-Host $_ }
    Invoke-Checked $adb @('-s',$Serial,'reverse',('tcp:'+$FakeGithubPort),('tcp:'+$FakeGithubPort))
    return $process
}
$catalog = Get-Content -Raw -LiteralPath (Join-Path $testRoot 'app\src\main\assets\catalog.json') | ConvertFrom-Json
$rdrRepo = @($catalog.mods | Where-Object { $_.id -eq 'rdr1' })[0].repo
$hubRepo = if ($catalog.PSObject.Properties.Name -contains 'hub' -and $catalog.hub.repo) { $catalog.hub.repo } else { 'dubrovskiy-yevhen-stakelogic/vr-mods-hub' }

# ---- fixture host checks ----------------------------------------------------------------------------------------
$fixtureDescription = if ($GameMode -like 'fixture-*') { Get-Content -Raw -LiteralPath (Join-Path $gameFixtureAssets 'game-fixtures\fixtures.json') | ConvertFrom-Json } else { $null }
$fixturePackage = 'org.vrmods.hub.fixture'
function Install-FixtureSet([string]$Set) {
    $dir = Join-Path $gameFixtureAssets ("game-fixtures\$Set")
    $files = @(Get-ChildItem -LiteralPath $dir -Filter '*.apk' | Sort-Object Name | Select-Object -ExpandProperty FullName)
    # Test setup only: the disposable fixture, never a game.
    Invoke-Checked $adb (@('-s',$Serial,'install-multiple','-r') + $files)
}
function Remove-OwnedFixture {
    $cleanup = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-game-cleanup' @{}
    if ($cleanup.uninstallOwnedGameFixture) { Invoke-Checked $adb @('-s',$Serial,'uninstall',$fixturePackage) }
    elseif ((Get-PmPaths $fixturePackage).Count -gt 0) { throw "$fixturePackage is installed but not signed by a game fixture key; run -CleanupOnly (legacy fixture) first" }
}
function Test-FixtureSet([string]$Step, [string]$Set, [string]$SplitSet) {
    $expected = $fixtureDescription.sets.$Set
    $paths = Get-PmPaths $fixturePackage
    Assert-Host ($paths.Count -eq 3) "$Step : pm path lists base + 2 splits"
    $pullDir = Join-Path $outputDir ("pulled-$Step"); New-Item -ItemType Directory -Force -Path $pullDir | Out-Null
    foreach ($path in $paths) {
        $local = Join-Path $pullDir ([IO.Path]::GetFileName($path))
        Invoke-Checked $adb @('-s',$Serial,'pull',$path,$local)
        $certs = (& (Join-Path $JavaHome 'bin\java.exe') -jar $apksigner verify --print-certs $local) -join "`n"
        Assert-Host ($certs -match ('certificate SHA-256 digest: ' + $expected.signerSha256)) "$Step : $([IO.Path]::GetFileName($path)) signed by fixture key $($expected.key)"
    }
    $base = Join-Path $pullDir 'base.apk'
    $baseSha = (Get-FileHash -Algorithm SHA256 -LiteralPath $base).Hash.ToLowerInvariant()
    Assert-Host ($baseSha -eq @($expected.apks | Where-Object { $_.split -eq 'base' })[0].sha256) "$Step : installed base.apk equals the staged $Set base"
    $splitExpected = @($fixtureDescription.sets.$SplitSet.apks | Where-Object { $_.split -ne 'base' } | ForEach-Object { $_.sha256 } | Sort-Object)
    $splitActual = @(Get-ChildItem -LiteralPath $pullDir -Filter 'split_*.apk' | ForEach-Object { (Get-FileHash -Algorithm SHA256 -LiteralPath $_.FullName).Hash.ToLowerInvariant() } | Sort-Object)
    Assert-Host (($splitExpected -join ',') -eq ($splitActual -join ',')) "$Step : split APKs equal the $SplitSet splits"
    $dump = Invoke-Adb @('shell','dumpsys','package',$fixturePackage)
    Assert-Host ((Get-DumpsysValue $dump 'installerPackageName') -eq 'org.vrmods.hub') "$Step : dumpsys installerPackageName=org.vrmods.hub"
    $basePath = @($paths | Where-Object { $_ -like '*/base.apk' })[0]
    $build = Get-RemoteBuildJson $basePath
    Assert-Host ($build -and $build.modVersion -eq $expected.modVersion) "$Step : unzip -p base.apk build.json modVersion $($expected.modVersion)"
    return $dump
}

# ---- run ---------------------------------------------------------------------------------------------------------
$before = Read-GameVersions
[IO.File]::WriteAllText((Join-Path $outputDir 'game-packages-before.json'), $before)
Invoke-Checked $adb @('-s',$Serial,'install','-r',$signed)
$testFailure = $null
$fakeGithub = $null
try {
    if ($GameMode) {
        $promptArg = if ($Prompts) { 'true' } else { '' }
        switch -Regex ($GameMode) {
            '^fixture-game$' {
                Remove-OwnedFixture
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-shell' @{}
                Install-FixtureSet 'stock-v1'
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-firstinstall' @{ prompts = $promptArg }
                $null = Test-FixtureSet 'firstinstall' 'hub-v1' 'hub-v1'
                $start = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-resume-start' @{ prompts = $promptArg }
                Invoke-Checked $adb @('-s',$Serial,'shell','am','force-stop','org.vrmods.hub')
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-resume-check' @{ runId = $start.runId }
                $dumpBefore = Invoke-Adb @('shell','dumpsys','package',$fixturePackage)
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-keyupdate' @{ prompts = $promptArg }
                $dumpAfter = Test-FixtureSet 'keyupdate' 'hub-v2' 'hub-v1'
                Assert-Host ((Get-DumpsysValue $dumpBefore 'firstInstallTime') -eq (Get-DumpsysValue $dumpAfter 'firstInstallTime')) 'keyupdate : dumpsys firstInstallTime unchanged'
                Assert-Host ((Get-DumpsysValue $dumpBefore 'lastUpdateTime') -ne (Get-DumpsysValue $dumpAfter 'lastUpdateTime')) 'keyupdate : dumpsys lastUpdateTime changed'
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-uninstall-keep-probe' @{ prompts = $promptArg }
                Remove-OwnedFixture
                Install-FixtureSet 'foreign-v1'
                $migrate = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-migrate' @{ prompts = $promptArg }
                $null = Test-FixtureSet 'migrate' 'hub-v1' 'hub-v1'
                $imported = Get-HashList (Invoke-Adb @('shell','for f in /sdcard/Android/data/org.vrmods.hub.fixture/files/rdrvr/save-import/*; do sha256sum "$f"; done'))
                Assert-Host ((($migrate.exportHashes | Sort-Object) -join ',') -eq ($imported -join ',')) 'migrate : host sha256sum of save-import equals the exported saves'
                if (-not $KeepFixture) { Remove-OwnedFixture }
                break
            }
            '^fixture-(shell|firstinstall|keyupdate|migrate|uninstall-keep-probe|game-cleanup)$' {
                $report = Invoke-GameInstrument 'GameFixtureSmoke' $GameMode @{ prompts = $promptArg }
                if ($GameMode -eq 'fixture-firstinstall' -or $GameMode -eq 'fixture-migrate') { $null = Test-FixtureSet $GameMode 'hub-v1' 'hub-v1' }
                if ($GameMode -eq 'fixture-keyupdate') { $null = Test-FixtureSet $GameMode 'hub-v2' 'hub-v1' }
                if ($GameMode -eq 'fixture-game-cleanup' -and $report.uninstallOwnedGameFixture -and -not $KeepFixture) { Invoke-Checked $adb @('-s',$Serial,'uninstall',$fixturePackage) }
                break
            }
            '^fixture-resume$' {
                $start = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-resume-start' @{ prompts = $promptArg }
                Invoke-Checked $adb @('-s',$Serial,'shell','am','force-stop','org.vrmods.hub')
                $null = Invoke-GameInstrument 'GameFixtureSmoke' 'fixture-resume-check' @{ runId = $start.runId }
                break
            }
            '^rdr-migrate-folder$' {
                # Saves without ADB (GAME-BUILD-PACK.md section 14), read-only: the SAF picker needs a person, so this stops at
                # the folder step and prints it. Nothing is installed or removed.
                $report = Invoke-GameInstrument 'GameSmoke' 'rdr-migrate-folder' @{}
                $folder = $report.savesFolder
                Write-Output ('Saves folder: chosen=' + $folder.chosen + ' valid=' + $folder.valid + ' saves=' + $folder.saves + ' written=' + $folder.written)
                if (-not $folder.valid) {
                    Write-Output 'Manual step: start RDR1 once with a VR mod that writes Documents/RDR1VR/saves (kit 0.3.1+) and quit; then in the Hub open RDR1 > Reinstall with saves > Choose saves folder, pick Documents/RDR1VR/saves and allow access. Then run -GameMode rdr-migrate-folder again.'
                } else {
                    Write-Output 'Folder ready. Start the migrate from the Hub UI with local ADB disconnected (the folder source), or run -GameMode rdr-migrate for the shell source.'
                }
                break
            }
            '^rdr-probe$' {
                $null = Invoke-GameInstrument 'GameSmoke' 'rdr-probe' @{ hubKeySha256 = $HubKeySha256; hashSplits = $(if ($SkipSplitHashes) { 'false' } else { '' }) }
                break
            }
            '^rdr-' {
                Write-Output "REAL GAME RUN: $GameMode on $Serial (typed confirmation given). Saves: pulled below before anything changes."
                $rdrDumpBefore = Invoke-Adb @('shell','dumpsys','package',$rdrPackage)
                [IO.File]::WriteAllText((Join-Path $outputDir 'rdr-dumpsys-before.txt'), $rdrDumpBefore)
                $savesDir = Join-Path $outputDir 'rdr-saves-before'
                New-Item -ItemType Directory -Force -Path $savesDir | Out-Null
                $null = Invoke-Adb @('pull','/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr/save-export',$savesDir)
                foreach ($config in @('vr.cfg','graphics.cfg','save-files.txt')) { $null = Invoke-Adb @('pull',('/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr/' + $config),$savesDir) }
                $localExport = @(Get-ChildItem -LiteralPath (Join-Path $savesDir 'save-export') -File -ErrorAction SilentlyContinue | ForEach-Object { (Get-FileHash -Algorithm SHA256 -LiteralPath $_.FullName).Hash.ToLowerInvariant() } | Sort-Object)
                Write-Output "Pulled $($localExport.Count) save-export files to $savesDir"
                if ($GameMode -ne 'rdr-migrate-finish') {
                    if (-not $PayloadDir) { throw "-PayloadDir is required for $GameMode (a directory with the signed .vrmod)" }
                    $fakeGithub = Start-FakeGithub $rdrRepo $PayloadDir
                }
                $extras = @{ confirmPackage = $ConfirmRealGame; prompts = $promptArg; hubKeySha256 = $HubKeySha256; fakeGithubPort = [string]$FakeGithubPort; runId = $RunId; until = $Until
                             hashSplits = $(if ($SkipSplitHashes) { 'false' } else { '' }); exportAfterMs = $(if ($ExportAfterMs -ge 0) { [string]$ExportAfterMs } else { '' }); requireExport = $(if ($RequireExport) { 'true' } else { '' })
                             hostUninstall = $(if ($HostUninstall) { 'true' } else { '' }); hostGameStart = $(if ($HostGameStart) { 'true' } else { '' }) }
                $report = Invoke-GameInstrument 'GameSmoke' $GameMode $extras
                if ($GameMode -eq 'rdr-resume' -and $Until -and $Until -ne 'DONE') { Write-Host "Resumed to $Until; install checks skipped"; break }
                $paths = Get-PmPaths $rdrPackage
                $rdrDumpAfter = Invoke-Adb @('shell','dumpsys','package',$rdrPackage)
                [IO.File]::WriteAllText((Join-Path $outputDir 'rdr-dumpsys-after.txt'), $rdrDumpAfter)
                $names = @($paths | ForEach-Object { [IO.Path]::GetFileName($_) } | Sort-Object)
                Assert-Host ($paths.Count -eq 7 -and (($names -join ',') -eq 'base.apk,split_data0.apk,split_data1.apk,split_game0.apk,split_game1.apk,split_game2.apk,split_game3.apk')) 'pm path lists base.apk + the 6 splits'
                Assert-Host ((Get-DumpsysValue $rdrDumpAfter 'versionCode') -eq '63226194') 'dumpsys versionCode=63226194'
                Assert-Host ((Get-DumpsysValue $rdrDumpAfter 'installerPackageName') -eq 'org.vrmods.hub') 'dumpsys installerPackageName=org.vrmods.hub'
                $build = Get-RemoteBuildJson (@($paths | Where-Object { $_ -like '*/base.apk' })[0])
                if ($report.payloadVersion) { Assert-Host ($build -and $build.modVersion -eq $report.payloadVersion) "unzip -p base.apk build.json modVersion $($report.payloadVersion)" }
                if ($report.keySha256) { Write-Output "Hub key (device-verified signer): $($report.keySha256)  -> pass -HubKeySha256 to rdr-keyupdate" }
                if ($GameMode -eq 'rdr-keyupdate') {
                    Assert-Host ((Get-DumpsysValue $rdrDumpBefore 'firstInstallTime') -eq (Get-DumpsysValue $rdrDumpAfter 'firstInstallTime')) 'dumpsys firstInstallTime unchanged'
                    Assert-Host ((Get-DumpsysValue $rdrDumpBefore 'lastUpdateTime') -ne (Get-DumpsysValue $rdrDumpAfter 'lastUpdateTime')) 'dumpsys lastUpdateTime changed'
                }
                foreach ($action in @($report.hostActions)) { if ($action) { Write-Output ('Host stand-in: ' + ($action | ConvertTo-Json -Compress -Depth 4)) } }
                if ($GameMode -eq 'rdr-migrate') {
                    if ($report.endWaiting -eq 'GAME_FIRST_START') {
                        # The Hub never creates files/ or files/rdrvr (they would stay uid 2000); the game's first start does.
                        Write-Output "Next: the user starts the game once to its main menu and quits, then run -GameMode rdr-migrate-finish -RunId $($report.runId) -ConfirmRealGame $rdrPackage (or add -HostGameStart)"
                    } else {
                        # save-import/* also matches the *.done files after the import start (the kit renames only after writing)
                        $imported = Get-HashList (Invoke-Adb @('shell','for f in /sdcard/Android/data/com.rockstargames.rdr/files/rdrvr/save-import/*; do sha256sum "$f"; done'))
                        $missing = @($localExport | Where-Object { $imported -notcontains $_ })
                        Assert-Host ($localExport.Count -gt 0 -and $missing.Count -eq 0) 'save-import (device sha256sum) holds every save pulled from save-export before the run'
                        if ($report.endState -ne 'DONE') { Write-Output "Next: the user starts the game once, then run -GameMode rdr-migrate-finish -RunId $($report.runId) -ConfirmRealGame $rdrPackage" }
                    }
                }
                if ($GameMode -eq 'rdr-migrate-finish' -and $report.endState -ne 'DONE') {
                    # resumed from GAME_FIRST_START without -HostGameStart: restored, now the import start is still to come
                    Write-Output "Job at $($report.endState)/$($report.endWaiting). Next: the user starts the game once more (it imports the saves) and quits, then run -GameMode rdr-migrate-finish -RunId $($report.runId) -ConfirmRealGame $rdrPackage (or add -HostGameStart)"
                }
                if (($GameMode -eq 'rdr-migrate-finish' -and $report.endState -eq 'DONE') -or $GameMode -eq 'rdr-firstinstall' -or $GameMode -eq 'rdr-keyupdate' -or ($GameMode -eq 'rdr-migrate' -and $report.endState -eq 'DONE')) {
                    $sets = Invoke-Adb @('shell','ls','/sdcard/Android/data/org.vrmods.hub/files/rdr-set/')
                    Assert-Host (-not $report.runId -or -not ($sets -match [regex]::Escape([string]$report.runId))) 'Output set directory removed from the Hub external files dir'
                }
                break
            }
            '^hub-selfupdate$' {
                if (-not $SelfUpdateDir) { throw '-SelfUpdateDir is required (directory with one VR-Mods-Hub-X.Y.Z.apk)' }
                $assets = @(Get-ChildItem -LiteralPath $SelfUpdateDir -Filter 'VR-Mods-Hub-*.apk')
                if ($assets.Count -ne 1 -or $assets[0].Name -notmatch '^VR-Mods-Hub-((0|[1-9][0-9]*)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?))\.apk$') { throw 'SelfUpdateDir must hold exactly one VR-Mods-Hub-X.Y.Z.apk' }
                $versionName = $Matches[1]
                $versionCode = [int]$Matches[2] * 10000 + [int]$Matches[3] * 100 + [int]$Matches[4]
                $badging = (& (Join-Path $buildTools 'aapt2.exe') dump badging $assets[0].FullName) -join "`n"
                Assert-Host ($badging -match "package: name='org.vrmods.hub' versionCode='$versionCode' versionName='$([regex]::Escape($versionName))'") "Offered APK is org.vrmods.hub $versionName ($versionCode)"
                $fakeGithub = Start-FakeGithub $hubRepo $SelfUpdateDir
                $null = Invoke-GameInstrument 'GameSmoke' 'hub-selfupdate' @{ expectVersionCode = [string]$versionCode; expectVersionName = $versionName; fakeGithubPort = [string]$FakeGithubPort } -AllowProcessReplace
                $deadline = (Get-Date).AddSeconds(120); $installedCode = ''
                while ((Get-Date) -lt $deadline) {
                    $installedCode = Get-DumpsysValue (Invoke-Adb @('shell','dumpsys','package','org.vrmods.hub')) 'versionCode'
                    if ($installedCode -eq [string]$versionCode) { break }
                    Start-Sleep -Seconds 2
                }
                Assert-Host ($installedCode -eq [string]$versionCode) "dumpsys org.vrmods.hub versionCode=$versionCode after the silent self-update"
                $null = Invoke-GameInstrument 'GameSmoke' 'hub-selfupdate-check' @{ expectVersionCode = [string]$versionCode; expectVersionName = $versionName }
                break
            }
        }
    } else {
    $modes = if ($CleanupOnly) { @('fixture-cleanup') } elseif ($BoostLiveOnly) { @('boost_live') } elseif ($CryptoOnly) { @('personal_crypto','boost_native') } elseif ($InstallOnly) { @('fixture-install','fixture-recovery','fixture-personal') } elseif ($LocalesOnly) { @('locales','locales-recovery') } elseif ($UiOnly) { @('ui') } else { @('full','recovery') }
    foreach ($mode in $modes) {
        if ($mode -eq 'recovery' -or $mode -eq 'locales-recovery' -or $mode -eq 'fixture-recovery') { Invoke-Checked $adb @('-s',$Serial,'shell','am','force-stop','org.vrmods.hub') }
        if ($mode -eq 'fixture-personal') {
            # Test setup only: add an empty owned config split, then exercise Hub's real inherit-existing update.
            Invoke-Checked $adb @('-s',$Serial,'install-multiple','-r',(Join-Path $fixtureAssets 'fixture-v2.apk'),(Join-Path $fixtureAssets 'fixture-config.apk'))
        }
        $runner = if ($InstallOnly -or $CleanupOnly) { 'org.vrmods.hub.smoke/org.vrmods.hub.smoke.FixtureInstallSmoke' } else { 'org.vrmods.hub.smoke/org.vrmods.hub.smoke.HubSmoke' }
        $runOutput = [System.Collections.Generic.List[string]]::new()
        $instrumentArgs = @('-s',$Serial,'shell','am','instrument','-w','-r','-e','mode',$mode)
        if ($ManualConfirm) { $instrumentArgs += @('-e','manual','true') }
        & $adb @instrumentArgs $runner 2>&1 | ForEach-Object { $runOutput.Add([string]$_); Write-Output $_ }
        $exitCode = $LASTEXITCODE
        $runText = ($runOutput | Out-String)
        [IO.File]::WriteAllText((Join-Path $outputDir ($mode+'.txt')), $runText)
        & $adb -s $Serial pull ('/sdcard/Android/data/org.vrmods.hub/files/smoke/'+$mode+'.json') (Join-Path $outputDir ($mode+'.json'))
        if (-not $InstallOnly -and -not $CryptoOnly -and -not $BoostLiveOnly -and -not $CleanupOnly) {
            & $adb -s $Serial pull ('/sdcard/Android/data/org.vrmods.hub/files/smoke/'+$mode+'-dom.json') (Join-Path $outputDir ($mode+'-dom.json'))
            & $adb -s $Serial pull ('/sdcard/Android/data/org.vrmods.hub/files/smoke/'+$mode+'-ui.png') (Join-Path $outputDir ($mode+'-ui.png'))
            & $adb -s $Serial pull ('/sdcard/Android/data/org.vrmods.hub/files/smoke/'+$mode+'-webview.png') (Join-Path $outputDir ($mode+'-webview.png'))
        }
        if ($exitCode -ne 0 -or $runText -notmatch 'INSTRUMENTATION_RESULT: passed=true') { throw "Device smoke failed in $mode mode; see $outputDir" }
        if ($CleanupOnly) {
            $cleanupReport = Get-Content -Raw -LiteralPath (Join-Path $outputDir 'fixture-cleanup.json') | ConvertFrom-Json
            if ($cleanupReport.passed -and $cleanupReport.uninstallOwnedFixture) { Invoke-Checked $adb @('-s',$Serial,'uninstall','org.vrmods.hub.fixture') }
        }
    }
    }
} catch { $testFailure = $_ }
finally {
    if ($fakeGithub) {
        try { Stop-Process -Id $fakeGithub.Id -Force -ErrorAction Stop } catch { }
        $null = Invoke-Adb @('reverse','--remove',('tcp:'+$FakeGithubPort))
    }
    if ($GameMode) { [IO.File]::WriteAllText((Join-Path $outputDir 'host-checks.json'), (ConvertTo-Json -Depth 4 -InputObject @($hostChecks))) }
    if ($CleanupOnly) { & $adb -s $Serial uninstall org.vrmods.hub.smoke }
    if ($CryptoOnly) {
        # The temporary test APK contains the local development fixture key: remove it after runtime checks.
        & $adb -s $Serial uninstall org.vrmods.hub.smoke
        foreach ($privateApk in @($signed,$unsigned,$aligned)) {
            if (Test-Path -LiteralPath $privateApk) { Remove-Item -LiteralPath $privateApk -Force }
        }
    }
    if ($InstallOnly -and -not $KeepFixture) {
        & $adb -s $Serial shell am instrument -w -r -e mode fixture-cleanup org.vrmods.hub.smoke/org.vrmods.hub.smoke.FixtureInstallSmoke
        & $adb -s $Serial pull /sdcard/Android/data/org.vrmods.hub/files/smoke/fixture-cleanup.json (Join-Path $outputDir 'fixture-cleanup.json')
        if ($LASTEXITCODE -eq 0) {
            $cleanupReport = Get-Content -Raw -LiteralPath (Join-Path $outputDir 'fixture-cleanup.json') | ConvertFrom-Json
            if ($cleanupReport.passed -and $cleanupReport.uninstallOwnedFixture) { & $adb -s $Serial uninstall org.vrmods.hub.fixture }
        }
    }
    $after = Read-GameVersions
    [IO.File]::WriteAllText((Join-Path $outputDir 'game-packages-after.json'), $after)
    if ($before -ne $after) { throw 'Game package metadata changed during smoke test; inspect before/after snapshots immediately' }
}
if ($testFailure) { throw $testFailure }
Write-Output "Smoke passed; guarded game package metadata unchanged. Reports: $outputDir"
