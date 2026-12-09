$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$output = Join-Path $root 'work\boost-tests'
$source = Join-Path $root 'app\src\main\java\org\vrmods\hub\boost'
$conscrypt = Join-Path $root 'app\libs\conscrypt-2.5.3.jar'
New-Item -ItemType Directory -Force -Path $output | Out-Null
& javac --release 17 -XDsuppressNotes -encoding UTF-8 -cp $conscrypt -d $output (Join-Path $source 'AdbCrypto.java') (Join-Path $source 'AdbTls.java') (Join-Path $source 'PairingContext.java') (Join-Path $source 'AdbPairingClient.java') (Join-Path $source 'LocalAdbClient.java') (Join-Path $root 'app\src\main\java\org\vrmods\hub\build\X509Builder.java') (Join-Path $PSScriptRoot 'boost\BoostProtocolTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Boost protocol test compilation failed' }
& java -cp ($output+';'+$conscrypt) org.vrmods.hub.boost.BoostProtocolTest (Join-Path $root 'work\boost-test-keys')
if ($LASTEXITCODE -ne 0) { throw 'Boost protocol tests failed' }
& node (Join-Path $PSScriptRoot 'boost\watcher-test.cjs')
if ($LASTEXITCODE -ne 0) { throw 'Boost watcher tests failed' }
