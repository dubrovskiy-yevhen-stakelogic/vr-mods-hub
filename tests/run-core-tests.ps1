$ErrorActionPreference = 'Stop'
$testRoot = Split-Path -Parent $PSScriptRoot
$testOutput = Join-Path $testRoot 'work\core-tests'
New-Item -ItemType Directory -Force -Path $testOutput | Out-Null
$sourceRoot = Join-Path $testRoot 'app\src\main\java\org\vrmods\hub\core'
$hubRoot = Join-Path $testRoot 'app\src\main\java\org\vrmods\hub'
& javac -encoding UTF-8 -d $testOutput (Join-Path $sourceRoot 'UpdatePolicy.java') (Join-Path $sourceRoot 'SafeArchive.java') (Join-Path $sourceRoot 'CoreMessages.java') (Join-Path $sourceRoot 'HubException.java') (Join-Path $hubRoot 'build\PackagePort.java') (Join-Path $PSScriptRoot 'core\UpdatePolicyTest.java') (Join-Path $PSScriptRoot 'core\SafeArchiveTest.java') (Join-Path $PSScriptRoot 'core\CoreMessagesTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Core test compilation failed' }
& java -cp $testOutput UpdatePolicyTest
if ($LASTEXITCODE -ne 0) { throw 'Update policy tests failed' }
& java -cp $testOutput SafeArchiveTest
if ($LASTEXITCODE -ne 0) { throw 'Safe archive tests failed' }
& java -cp $testOutput CoreMessagesTest
if ($LASTEXITCODE -ne 0) { throw 'Core message contract tests failed' }

# Background notification policy: pure static methods, compiled against the SDK stubs (never executed).
$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { 'C:\Dev\android-toolchain\sdk' }
$androidJar = Join-Path $sdk 'platforms\android-35\android.jar'
if (Test-Path -LiteralPath $androidJar) {
    $backgroundOutput = Join-Path $testRoot 'work\background-tests'
    New-Item -ItemType Directory -Force -Path $backgroundOutput | Out-Null
    $libraries = @(Get-ChildItem -LiteralPath (Join-Path $testRoot 'app\libs') -Filter '*.jar' -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    $classpath = (@($androidJar, $testOutput) + $libraries) -join ';'
    # javac prints deprecation notes for sources pulled in through -sourcepath. Windows PowerShell 5.1 turns any stderr
    # line of a native command into an error under 'Stop', so the exit code alone decides here.
    $ErrorActionPreference = 'Continue'
    & javac --release 17 -encoding UTF-8 -proc:none -XDsuppressNotes -cp $classpath -sourcepath (Join-Path $testRoot 'app\src\main\java') -implicit:none -d $backgroundOutput (Join-Path $hubRoot 'background\BackgroundChecks.java') (Join-Path $PSScriptRoot 'background\BackgroundPolicyTest.java') 2>&1 | ForEach-Object { "$_" }
    $javacExit = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($javacExit -ne 0) { throw 'Background policy test compilation failed' }
    & java -cp ($backgroundOutput + ';' + $classpath) org.vrmods.hub.background.BackgroundPolicyTest
    if ($LASTEXITCODE -ne 0) { throw 'Background policy tests failed' }
} else { Write-Output "SKIP: background policy tests (android.jar not found at $androidJar)" }

# Bundled catalog contract (docs/GAME-BUILD-PACK.md section 7).
$catalog = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $testRoot 'app\src\main\assets\catalog.json') | ConvertFrom-Json
$checks = 0
function Expect([bool]$condition, [string]$description) { if (-not $condition) { throw "Catalog check failed: $description" }; $script:checks++ }
$ids = @($catalog.mods | ForEach-Object { $_.id })
Expect (($ids | Select-Object -Unique).Count -eq $ids.Count) 'unique mod ids'
Expect (-not ($ids -contains 'hub')) 'the id "hub" is reserved for the self-update entry'
$hub = $catalog.hub
Expect ($null -ne $hub) 'hub object present'
Expect ($hub.packageName -eq 'org.vrmods.hub') 'hub package'
Expect ($hub.repo -match '^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$') 'hub repo'
Expect ($hub.repoStatus -eq 'unconfirmed') 'hub repo is marked unconfirmed until the developer confirms it'
Expect ($hub.assetPattern -ceq 'VR-Mods-Hub-*.apk') 'hub asset pattern'
Expect ($hub.updatePolicy -eq 'apk' -and $hub.channel -eq 'stable') 'hub policy and channel'
Expect ($hub.signerSha256 -ceq '117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802') 'hub signer pin'
$rdr = @($catalog.mods | Where-Object { $_.id -eq 'rdr1' })[0]
Expect ($rdr.updatePolicy -eq 'game-build') 'rdr1 uses the game-build policy'
Expect ($rdr.repo -eq 'dubrovskiy-yevhen-stakelogic/rdr1-quest') 'rdr1 repo unchanged'
Expect ((@($rdr.packageNames) -join ',') -eq 'com.rockstargames.rdr,com.netflix.NGP.Kamo') 'rdr1 package names unchanged'
$targets = @($rdr.gameBuild.targets)
Expect ($targets.Count -eq 1) 'one rdr1 target'
$t = $targets[0]
Expect ($t.packageName -eq 'com.rockstargames.rdr' -and $t.engineVariant -eq 'variant-1' -and $t.baseVersionCode -eq 63226194) 'rdr1 target identity'
Expect ($t.enginePath -eq 'lib/arm64-v8a/librdr.so' -and $t.engineSize -eq 1323108640 -and $t.engineCrc32 -ceq '806ae375') 'rdr1 engine entry'
Expect ($t.engineSha256 -ceq '3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3') 'rdr1 engine sha'
Expect ((@($t.stockSignerSha256) -join ',') -ceq 'a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8') 'rdr1 stock signer'
Expect ((@($t.splits) -join ',') -ceq 'data0,data1,game0,game1,game2,game3') 'rdr1 split set (sorted)'
$refused = @($rdr.gameBuild.refused)
Expect ($refused.Count -eq 1 -and $refused[0].packageName -eq 'com.netflix.NGP.Kamo' -and $refused[0].reason -eq 'netflix') 'Netflix is refused'
foreach ($mod in $catalog.mods) { if ($mod.id -ne 'rdr1') { Expect ($mod.updatePolicy -ne 'game-build') "only rdr1 uses game-build ($($mod.id))" } }
Write-Output "Passed $checks catalog contract checks"
