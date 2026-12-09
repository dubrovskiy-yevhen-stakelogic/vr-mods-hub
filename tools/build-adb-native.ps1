param([string]$Sdk='C:\Dev\android-toolchain\sdk')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$ndk = Join-Path $Sdk 'ndk\27.2.12479018'
$clang = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang++.exe'
if (-not (Test-Path -LiteralPath $clang)) { throw "NDK compiler missing: $clang" }
$work = Join-Path $root 'work\adb-deps'
$dest = Join-Path $root 'app\src\main\jniLibs\arm64-v8a'
$jars = Join-Path $root 'app\libs'
New-Item -ItemType Directory -Force -Path $work,$dest,$jars | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
foreach ($dependency in @(@('conscrypt-android-2.5.3.aar','conscrypt'),@('boringssl-20250114.aar','boringssl'))) {
    $archive = Join-Path $root ('deps\adb\'+$dependency[0])
    $expected = if ($dependency[1] -eq 'conscrypt') { '551AE4E301C571760D1791E647DB6ED1DCB10D34DCAE7AA12B67F220F2CE98D1' } else { '366C9AF78CEE572FFCFAD6E8C17650646B9F79492E8177D35226A2A5569F3FBC' }
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $expected) { throw "Pinned dependency checksum mismatch: $archive" }
    $unpacked = Join-Path $work $dependency[1]
    if (-not (Test-Path -LiteralPath $unpacked)) { [IO.Compression.ZipFile]::ExtractToDirectory($archive,$unpacked) }
}
Copy-Item -LiteralPath (Join-Path $work 'conscrypt\classes.jar') -Destination (Join-Path $jars 'conscrypt-2.5.3.jar') -Force
Copy-Item -LiteralPath (Join-Path $work 'conscrypt\jni\arm64-v8a\libconscrypt_jni.so') -Destination $dest -Force
$crypto = Join-Path $work 'boringssl\prefab\modules\crypto_static'
& $clang '--target=aarch64-linux-android26' '-shared' '-fPIC' '-O2' '-std=c++17' '-fno-exceptions' '-fno-rtti' '-nostdlib++' '-fvisibility=hidden' '-Wl,-z,max-page-size=16384' '-Wl,--exclude-libs,ALL' '-Wl,--no-undefined' ('-I'+(Join-Path $crypto 'include')) (Join-Path $root 'app\src\main\cpp\adb_pairing.cpp') (Join-Path $crypto 'libs\android.arm64-v8a\libcrypto_static.a') '-ldl' '-o' (Join-Path $dest 'libvrhub_pairing.so')
if ($LASTEXITCODE -ne 0) { throw 'ADB pairing native compilation failed' }
Get-Item (Join-Path $dest '*.so'),(Join-Path $jars 'conscrypt-2.5.3.jar') | Select-Object Name,Length
