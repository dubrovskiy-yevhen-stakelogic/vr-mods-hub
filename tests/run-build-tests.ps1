# Compiles org.vrmods.hub.build (pure Java 17 + apksig) and tests/build on the PC and runs every *Test class.
# Optional real-data harness (GAME-BUILD-PACK.md): pass -RealRecipe (kit recipe dir) to rebuild a real set with a
# throwaway test key and compare it with -RealReference (a kit build of the same version). It is skipped otherwise.
param(
    [string]$JavaHome = 'C:\Dev\android-toolchain\jdk21',
    [string]$RealInput = $env:VRMODS_REAL_INPUT,
    [string]$RealRecipe = $env:VRMODS_REAL_RECIPE,
    [string]$RealReference = $env:VRMODS_REAL_REFERENCE,
    [string]$RealOut = (Join-Path $PSScriptRoot '..\work\harness-out'),
    [ValidateSet('quick','full')][string]$RealCompare = 'full',
    [switch]$RealDeep
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$work = Join-Path $root 'work'
$classes = Join-Path $work 'build-test-classes'
$apksig = Join-Path $root 'app\libs\apksig-35.0.0.jar'
if (-not (Test-Path $apksig)) { throw "Missing $apksig (run tools/prepare-apksig.ps1)" }
$javac = Join-Path $JavaHome 'bin\javac.exe'
$java = Join-Path $JavaHome 'bin\java.exe'
if (Test-Path $classes) { Remove-Item -Recurse -Force $classes }
New-Item -ItemType Directory -Force -Path $classes | Out-Null

$sources = @(Get-ChildItem (Join-Path $root 'app\src\main\java\org\vrmods\hub\build') -Filter '*.java' | ForEach-Object FullName) +
           @(Get-ChildItem (Join-Path $PSScriptRoot 'build') -Filter '*.java' | ForEach-Object FullName)
& $javac --release 17 -XDsuppressNotes -encoding UTF-8 -cp $apksig -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Build test compilation failed' }

# The package must stay free of Android and org.json (it runs on the PC and on the headset).
$forbidden = Select-String -Path (Join-Path $root 'app\src\main\java\org\vrmods\hub\build\*.java') -Pattern '^\s*import\s+(android\.|org\.json\.)'
if ($forbidden) { $forbidden | ForEach-Object { Write-Output $_ }; throw 'org.vrmods.hub.build must not import android.* or org.json' }

$cp = "$classes;$apksig"
$failed = @()
foreach ($test in Get-ChildItem (Join-Path $PSScriptRoot 'build') -Filter '*Test.java' | Sort-Object Name) {
    $name = [IO.Path]::GetFileNameWithoutExtension($test.Name)
    & $java -cp $cp $name $work
    if ($LASTEXITCODE -ne 0) { $failed += $name }
}
if ($failed.Count -gt 0) { throw ('Build tests failed: ' + ($failed -join ', ')) }
Write-Output 'All build tests passed.'

# ---- real-data harness (optional) ----
if (-not $RealRecipe -or -not $RealInput -or -not (Test-Path (Join-Path $RealRecipe 'manifest.json')) -or -not (Test-Path (Join-Path $RealInput 'base.apk'))) {
    Write-Output 'SKIP real-data harness (set -RealRecipe <kit recipe dir> or VRMODS_REAL_RECIPE; and -RealInput <stock set dir> or VRMODS_REAL_INPUT).'
    exit 0
}
$keys = Join-Path $work 'build-harness-key'
New-Item -ItemType Directory -Force -Path $keys | Out-Null
$keystore = Join-Path $keys 'harness.p12'
# Throwaway test key: a random password per run, passed through the environment, never printed.
$env:VRMODS_HARNESS_STOREPASS = [Guid]::NewGuid().ToString('N')
if (Test-Path $keystore) { Remove-Item -Force $keystore }
# keytool and the harness log to stderr; Windows PowerShell 5.1 would turn that into a terminating error under 'Stop'.
$ErrorActionPreference = 'Continue'
& (Join-Path $JavaHome 'bin\keytool.exe') -genkeypair -keystore $keystore -storetype PKCS12 -storepass:env VRMODS_HARNESS_STOREPASS -alias harness -keyalg RSA -keysize 3072 -validity 3650 -dname 'CN=VR Mods Hub harness test key' 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
$out = Join-Path $RealOut (Get-Date -Format 'yyyyMMdd-HHmmss')
$harnessArgs = @('build', '--input', $RealInput, '--recipe', $RealRecipe, '--keystore', $keystore, '--alias', 'harness', '--storepass-env', 'VRMODS_HARNESS_STOREPASS', '--out', $out, '--compare', $RealCompare)
if ($RealReference) { $harnessArgs += @('--reference', $RealReference) }
if ($RealDeep) { $harnessArgs += '--deep' }
& $java -Xmx1g -cp $cp BuildHarness @harnessArgs
$rc = $LASTEXITCODE
Remove-Item Env:\VRMODS_HARNESS_STOREPASS
if ($rc -ne 0) { throw "Real-data harness failed (exit $rc); output in $out" }
Write-Output "Real-data harness passed; output in $out"
