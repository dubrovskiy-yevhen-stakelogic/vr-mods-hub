param(
    [string]$JavaHome = 'C:\Dev\android-toolchain\jdk21',
    [string]$Sdk = 'C:\Dev\android-toolchain\sdk'
)
$ErrorActionPreference = 'Stop'
$testRoot = Split-Path -Parent $PSScriptRoot
$source = Join-Path $testRoot 'app\src\main\java\org\vrmods\hub'
$apksig = Join-Path $testRoot 'app\libs\apksig-35.0.0.jar'
$conscrypt = Join-Path $testRoot 'app\libs\conscrypt-2.5.3.jar'
$javac = Join-Path $JavaHome 'bin\javac.exe'
$java = Join-Path $JavaHome 'bin\java.exe'

# 1. X509Builder (pure Java, org.vrmods.hub.build).
$x509Output = Join-Path $testRoot 'work\x509-builder-test-classes'
New-Item -ItemType Directory -Force -Path $x509Output | Out-Null
& $javac --release 17 -XDsuppressNotes -encoding UTF-8 -d $x509Output (Join-Path $source 'build\X509Builder.java') (Join-Path $PSScriptRoot 'build\X509BuilderTest.java')
if ($LASTEXITCODE -ne 0) { throw 'X509Builder test compilation failed' }
& $java -cp $x509Output X509BuilderTest
if ($LASTEXITCODE -ne 0) { throw 'X509Builder tests failed' }

# 2. SigningKeys: import, kit constant-password auto-try, Hub key generation, PKCS12 export, apksig signing.
$testOutput = Join-Path $testRoot 'work\signing-key-test-classes'
New-Item -ItemType Directory -Force -Path $testOutput | Out-Null
& $javac --release 17 -XDsuppressNotes -encoding UTF-8 -cp $apksig -d $testOutput (Join-Path $source 'personal\SigningKeys.java') (Join-Path $source 'build\X509Builder.java') (Join-Path $PSScriptRoot 'personal\SigningKeysTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Signing-key test compilation failed' }
& $java -cp ($testOutput + ';' + $apksig) SigningKeysTest (Join-Path $testRoot 'work')
if ($LASTEXITCODE -ne 0) { throw 'Signing-key tests failed' }

# 3. Compile-only check of the Android key code (HubKeys, SigningKeyVault, AdbTls) against android.jar.
$platform = Join-Path $Sdk 'platforms\android-35\android.jar'
if (Test-Path $platform) {
    $androidOutput = Join-Path $testRoot 'work\signing-key-android-classes'
    New-Item -ItemType Directory -Force -Path $androidOutput | Out-Null
    & $javac --release 17 -XDsuppressNotes -encoding UTF-8 -proc:none -cp ($platform + ';' + $conscrypt) -d $androidOutput `
        (Join-Path $source 'build\X509Builder.java') (Join-Path $source 'personal\SigningKeys.java') `
        (Join-Path $source 'personal\SigningKeyVault.java') (Join-Path $source 'game\HubKeys.java') (Join-Path $source 'boost\AdbTls.java')
    if ($LASTEXITCODE -ne 0) { throw 'Android key code compile check failed' }
    Write-Output 'PASS Android key code compiles against android-35'
} else {
    Write-Output "SKIP Android key code compile check (no $platform)"
}
