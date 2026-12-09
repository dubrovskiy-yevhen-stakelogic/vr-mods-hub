param(
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$Sdk = 'C:\Dev\android-toolchain\sdk',
    [switch]$Run,
    [switch]$TemporaryLegacySetup
)
$ErrorActionPreference = 'Stop'
if (-not $Serial) { throw 'Pass -Serial <headset serial> (or set ANDROID_SERIAL).' }
if (-not $Run) {
    Write-Output 'Plan only: record CPU/GPU, boot ID and ADB ports; run BoostLiveSmoke; independently verify restoration.'
    Write-Output 'With -TemporaryLegacySetup, temporarily enable port 5555 only when originally in USB mode, then restore USB in finally.'
    Write-Output 'Run only when the headset is ready for the ordinary ADB trust prompt.'
    return
}
$root = Split-Path -Parent $PSScriptRoot
$adb = Join-Path $Sdk 'platform-tools\adb.exe'
$reportDir = Join-Path $root ('work\boost-live-coordination\' + [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $reportDir | Out-Null
$reportPath = Join-Path $reportDir 'coordination.json'
$report = [ordered]@{ serial=$Serial; startedAt=[DateTime]::UtcNow.ToString('o'); temporaryLegacyRequested=[bool]$TemporaryLegacySetup; scope='App-owned balanced profile and restoration; no games launched'; passed=$false }

function Write-Report {
    [IO.File]::WriteAllText($reportPath, ($report | ConvertTo-Json -Depth 8), [Text.UTF8Encoding]::new($false))
}
function Invoke-AdbBounded([string[]]$Arguments, [int]$TimeoutSeconds=20) {
    # All arguments here are constant command/property names or validated serials/numbers.
    # No shell script text, user paths or shell quoting is accepted by this helper.
    $allArguments = @('-s',$Serial) + $Arguments
    foreach ($argument in $allArguments) {
        if ($argument -notmatch '^[A-Za-z0-9_./:-]+$') { throw 'Unexpected argument in bounded ADB helper' }
    }
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName=$adb; $start.Arguments=($allArguments -join ' ')
    $start.UseShellExecute=$false; $start.CreateNoWindow=$true
    $start.RedirectStandardOutput=$true; $start.RedirectStandardError=$true
    $process=[Diagnostics.Process]::new(); $process.StartInfo=$start
    try {
        if (-not $process.Start()) { throw 'Could not start ADB' }
        $outputTask=$process.StandardOutput.ReadToEndAsync(); $errorTask=$process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($TimeoutSeconds*1000)) {
            try { $process.Kill() } catch { }
            throw "ADB timed out: $($Arguments -join ' ')"
        }
        $output=$outputTask.GetAwaiter().GetResult(); $errorText=$errorTask.GetAwaiter().GetResult()
        if ($process.ExitCode -ne 0) { throw "ADB failed: $($Arguments -join ' '): $errorText" }
        return $output.Trim()
    } finally { $process.Dispose() }
}
function Wait-Usb {
    $stable=0
    for ($attempt=0; $attempt -lt 12; $attempt++) {
        try {
            # get-state alone can briefly report the old transport before adbd
            # re-enumerates. Require real shell replies spanning several seconds.
            $actualSerial=Invoke-AdbBounded @('shell','getprop','ro.serialno') 3
            if ($actualSerial -eq $Serial) { $stable++ } else { $stable=0 }
            if ($stable -ge 3) { return }
        } catch { $stable=0 }
        Start-Sleep -Seconds 1
    }
    throw 'Quest 3 did not return on the same authorized USB connection'
}
function Read-State {
    return [ordered]@{
        cpu=[string](Invoke-AdbBounded @('shell','getprop','debug.oculus.cpuLevel'))
        gpu=[string](Invoke-AdbBounded @('shell','getprop','debug.oculus.gpuLevel'))
        tcpPort=[string](Invoke-AdbBounded @('shell','getprop','service.adb.tcp.port'))
        persistentTcpPort=[string](Invoke-AdbBounded @('shell','getprop','persist.adb.tcp.port'))
        listenAddresses=[string](Invoke-AdbBounded @('shell','getprop','service.adb.listen_addrs'))
        tlsPort=[string](Invoke-AdbBounded @('shell','getprop','service.adb.tls.port'))
        bootId=[string](Invoke-AdbBounded @('shell','cat','/proc/sys/kernel/random/boot_id'))
    }
}
$before=$null; $changedLegacy=$false; $smokeAttempted=$false; $failure=$null; $cleanupFailure=$null
try {
    $before=Read-State
    $report.before=$before; Write-Report
    $effectivePort=if ($before.tcpPort -ne '') { $before.tcpPort } else { $before.persistentTcpPort }
    if ($TemporaryLegacySetup -and $before.listenAddresses -ne '') { throw 'Custom ADB listen addresses are configured; this test will not replace them.' }
    if ($TemporaryLegacySetup -and $effectivePort -ne '5555') {
        if ($effectivePort -notin @('','0','-1')) { throw 'Another legacy ADB port is configured; this test will not replace it.' }
        $changedLegacy=$true
        $report.phase='enabling_temporary_legacy'; Write-Report
        Invoke-AdbBounded @('tcpip','5555') | Write-Output
        Wait-Usb
        $report.temporaryLegacyEnabled=$true; Write-Report
    }
    $report.phase='app_apply_restore'; Write-Report
    Write-Output 'Running the app transport test. If Quest displays the normal debugging trust prompt, the user must accept it.'
    $smokeAttempted=$true
    & (Join-Path $PSScriptRoot 'run-device-smoke.ps1') -Serial $Serial -Sdk $Sdk -Run -BoostLiveOnly
    $after=Read-State; $report.afterTest=$after
    if ($after.bootId -ne $before.bootId) { throw 'The headset rebooted during the test; the result cannot prove restoration.' }
    if ($after.cpu -ne $before.cpu -or $after.gpu -ne $before.gpu) {
        throw 'CPU/GPU differ from baseline. Do not overwrite them via USB; inspect the app report and recover through its ownership journal.'
    }
    $report.passed=$true
} catch {
    $failure=$_; $report.failure=[string]$_
} finally {
    if ($changedLegacy) {
        try {
            Wait-Usb
            Invoke-AdbBounded @('usb') | Write-Output
            Wait-Usb
            $report.usbRestoreCommandSucceeded=$true
            $report.usbRestored=$false # Confirmed only by final property read below.
        } catch { $cleanupFailure=$_; $report.usbRestored=$false; $report.cleanupFailure=[string]$_; $report.passed=$false }
    }
    try {
        $finalState=Read-State; $report.final=$finalState
        if ($changedLegacy) {
            $report.usbRestored=$finalState.tcpPort -in @('','0','-1')
            if (-not $report.usbRestored) {
                $report.passed=$false
                $report.finalVerificationFailure='A legacy TCP port is still active after USB restoration.'
            }
        }
        if ($null -ne $before -and ($finalState.bootId -ne $before.bootId -or $finalState.cpu -ne $before.cpu -or $finalState.gpu -ne $before.gpu)) {
            $report.passed=$false
            $report.finalVerificationFailure='Final boot ID or CPU/GPU no longer match baseline; no direct property overwrite was attempted.'
        }
    } catch { $report.finalReadError=[string]$_; $report.passed=$false; if ($changedLegacy) { $report.usbRestored=$false } }
    if ($smokeAttempted) {
        try {
            $smokePackages=Invoke-AdbBounded @('shell','pm','list','packages','org.vrmods.hub.smoke')
            if (($smokePackages -split '\r?\n') -contains 'package:org.vrmods.hub.smoke') {
                Invoke-AdbBounded @('uninstall','org.vrmods.hub.smoke') | Write-Output
                $remaining=Invoke-AdbBounded @('shell','pm','list','packages','org.vrmods.hub.smoke')
                if (($remaining -split '\r?\n') -contains 'package:org.vrmods.hub.smoke') { throw 'Smoke package removal was not confirmed.' }
            }
            $report.smokePackageRemoved=$true
        } catch { $report.smokePackageRemoved=$false; $report.smokeCleanupFailure=[string]$_; $report.passed=$false }
    }
    $report.phase='finished'; $report.finishedAt=[DateTime]::UtcNow.ToString('o'); Write-Report
    Write-Output "Coordination report: $reportPath"
}
if ($cleanupFailure) { throw $cleanupFailure }
if ($failure) { throw $failure }
if (-not $report.passed) { throw 'Live boost check did not pass; inspect the coordination report.' }
Write-Output 'Live boost test passed; baseline CPU/GPU restored and temporary USB-mode change cleaned up.'
