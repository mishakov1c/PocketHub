param(
    [Parameter(Mandatory=$true)][ValidateSet('android-send','android-return')][string]$Phase,
    [Parameter(Mandatory=$true)][ValidatePattern('\Aemulator-[0-9]+\z')][string]$Serial,
    [Parameter(Mandatory=$true)][string]$Adb,
    [ValidateSet('Reminders','Lists')][string]$Scenario = 'Reminders',
    [string]$Aapt2, [string]$LabApk, [string]$TestApk,
    [string]$LabSha256, [string]$TestSha256,
    [ValidatePattern('\A[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\z')][string]$Space
)
$ErrorActionPreference = 'Stop'
$lab = 'dev.mishakov.pockethub.release.synclab'
$test = "$lab.test"
function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments=$true)][string[]]$ArgsForAdb)
    $response = & $Adb -s $Serial @ArgsForAdb
    if ($LASTEXITCODE -ne 0) { throw "ADB failed for isolated emulator $Serial." }
    return $response
}
if ((Invoke-Adb shell getprop ro.kernel.qemu | Out-String).Trim() -ne '1') { throw 'Emulator required.' }
if ((Invoke-Adb shell getprop sys.boot_completed | Out-String).Trim() -ne '1') { throw 'Emulator has not completed boot.' }
function Check-Apk($apk,$sha,$package) {
    if (!(Test-Path -LiteralPath $apk -PathType Leaf) -or $sha -notmatch '\A[0-9a-fA-F]{64}\z' -or
        (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash -ine $sha) { throw 'Unexpected paired-lab APK hash.' }
    $badging = & $Aapt2 dump badging $apk
    if ($LASTEXITCODE -ne 0 -or !($badging -match "^package: name='$([regex]::Escape($package))' ")) {
        throw "Refusing to install a non-lab APK: expected $package."
    }
}
function Installed($package) {
    ((Invoke-Adb shell pm list packages $package) | ForEach-Object { $_.Trim() }) -ccontains "package:$package"
}
if ($Phase -eq 'android-send') {
    if (!$Aapt2 -or !$LabApk -or !$TestApk) { throw 'Supply paired build outputs and their exact hashes.' }
    Check-Apk $LabApk $LabSha256 $lab
    Check-Apk $TestApk $TestSha256 $test
    if ((Installed $lab) -or (Installed $test)) { throw 'Fresh disposable emulator profile required; no APK will be overwritten.' }
    Invoke-Adb install $LabApk | Out-Host
    Invoke-Adb install $TestApk | Out-Host
} elseif (!$Space -or !(Installed $lab) -or !(Installed $test)) {
    throw 'The same emulator, paired APKs and agreed space ID are required for the return phase.'
}
$extra = @()
if ($Phase -eq 'android-return') { $extra = @('-e','syncLabPairSpace',$Space) }
$testClass = if ($Scenario -eq 'Lists') {
    'dev.mishakov.pockethub.sync.SyncLabPairedShoppingTest'
} else {
    'dev.mishakov.pockethub.sync.SyncLabPairedReminderTest'
}
$instrumentArgs = @('shell','am','instrument','-w','-e','class',
    $testClass,'-e','syncLabPairPhase',$Phase) +
    $extra + @("$test/androidx.test.runner.AndroidJUnitRunner")
$out = Invoke-Adb -ArgsForAdb $instrumentArgs
$out | Out-Host
if (!(($out | Out-String) -match 'OK \(1 test\)')) { throw 'Paired Android instrumentation failed.' }
$boundary = if ($Phase -eq 'android-send') {'SENT'} else {'RETURNED'}
$prefix = if ($Scenario -eq 'Lists') {'SYNC_LAB_ANDROID_LISTS_'} else {'SYNC_LAB_ANDROID_'}
$marker = $out | Select-String -Pattern "$prefix$boundary space=([0-9a-f-]{36})"
if (!$marker) { throw 'No verified paired Android boundary.' }
$marker.Matches[0].Groups[1].Value
