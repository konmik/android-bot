param(
    [ValidateSet('all', 'settingsSummaryMatchesPiDefault', 'defaultModelSectionMatchesPiDefault', 'chatStartupSavesPiDefaultBeforeSettingsOpen', 'pickerSavesPiDefaultWithoutChangingCurrentConversation')]
    [string]$Case = 'all'
)

$ErrorActionPreference = 'Stop'
$repository = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$picker = Join-Path $env:USERPROFILE '.codex/skills/pick-emulator/scripts/pick-emulator.ps1'
$previousSerial = $env:ANDROID_SERIAL
Push-Location $repository
try {
    $picked = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $picker
    if ($LASTEXITCODE -ne 0) { throw 'Could not select the personal emulator.' }
    $device = ($picked -join "`n") | ConvertFrom-Json
    if ($device.Avd -notlike '*personal*' -or !$device.Serial) { throw 'The selected emulator must contain personal in its name.' }
    $env:ANDROID_SERIAL = $device.Serial
    $test = 'com.zoffl.mybot.SettingsDefaultModelVerificationTest'
    if ($Case -ne 'all') { $test += "#$Case" }
    & .\gradlew.bat :androidApp:connectedDebugAndroidTest '-PverificationApplicationId=com.zoffl.mybot.verification' "-Pandroid.testInstrumentationRunnerArguments.class=$test" --console=plain -q
    $result = $LASTEXITCODE
} finally {
    $env:ANDROID_SERIAL = $previousSerial
    Pop-Location
}
exit $result
