param(
    [ValidatePattern('^emulator-\d+$')][string]$Serial = 'emulator-5568',
    [ValidateSet('Boot','Doze','Stop','Clock')][string[]]$Scenarios = @('Doze','Boot','Stop')
)
$ErrorActionPreference = 'Stop'
$app = 'dev.listva.debug'
$component = "$app/dev.listva.MainActivity"
$runner = "$app.test/androidx.test.runner.AndroidJUnitRunner"

function Invoke-TestAdb {
    $result = & adb -s $Serial @args
    if ($LASTEXITCODE) { throw "ADB failed on $Serial ($args)" }
    $result
}
function Wait-Until([int]$Seconds, [scriptblock]$Condition, [string]$Message) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        if (& $Condition) { return }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    throw $Message
}
function Invoke-Fixture([string]$Phase, [string]$Id, [int]$Seconds = 25) {
    $result = Invoke-TestAdb shell am instrument -w -e class dev.listva.ReminderLifecycleFixture -e reminderPhase $Phase -e reminderId $Id -e reminderSeconds $Seconds $runner
    if (-not ($result -match '^OK \(1 test\)')) { throw ($result -join [Environment]::NewLine) }
}
function Test-Notification([string]$Id) {
    [bool]((Invoke-TestAdb shell cmd notification list) -match "dev.listva.debug\|1\|$Id\|")
}
function Start-Listva {
    $result = Invoke-TestAdb shell am start -W -n $component
    if (-not ($result -match '^Status: ok')) { throw ($result -join [Environment]::NewLine) }
}

$hardware = Invoke-TestAdb shell getprop ro.hardware
if ($hardware -notin @('ranchu','goldfish')) { throw 'SDK emulator required' }
Invoke-TestAdb install -r app/build/outputs/apk/debug/app-debug.apk
Invoke-TestAdb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
Start-Listva
Invoke-TestAdb shell appops set $app SCHEDULE_EXACT_ALARM allow

foreach ($scenario in $Scenarios) {
    $id = 'lifecycle-' + $scenario.ToLowerInvariant() + '-' + [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    try {
        Invoke-Fixture stage $id
        if (Test-Notification $id) { throw 'Notification already delivered before system transition' }
        $expired = "No active notification for $id"
        switch ($scenario) {
            'Clock' {
                $automatic = Invoke-TestAdb shell settings get global auto_time
                $original = [long](Invoke-TestAdb shell date +%s) * 1000
                $elapsed = [Diagnostics.Stopwatch]::StartNew()
                try {
                    Invoke-TestAdb shell settings put global auto_time 0
                    Invoke-TestAdb shell cmd alarm set-time ($original + $elapsed.ElapsedMilliseconds + 120000)
                    if (([long](Invoke-TestAdb shell date +%s) * 1000 - $original) -lt 100000) {
                        throw 'The emulator did not accept the requested clock change'
                    }
                    Wait-Until 45 { Test-Notification $id } $expired
                } finally {
                    try {
                        Invoke-TestAdb shell cmd alarm set-time ($original + $elapsed.ElapsedMilliseconds)
                    } finally {
                        if ($automatic -eq 'null') {
                            Invoke-TestAdb shell settings delete global auto_time
                        } else {
                            Invoke-TestAdb shell settings put global auto_time $automatic
                        }
                    }
                }
            }
            'Doze' {
                Invoke-TestAdb shell input keyevent 223
                Invoke-TestAdb shell dumpsys deviceidle force-idle deep
                $state = Invoke-TestAdb shell dumpsys deviceidle get deep
                if ($state -ne 'IDLE') { throw "Expected deep Doze, found $state" }
                Wait-Until 120 { Test-Notification $id } $expired
                if ((Invoke-TestAdb shell dumpsys deviceidle get deep) -ne 'IDLE') { throw 'Doze ended before verification' }
            }
            'Boot' {
                Invoke-TestAdb reboot
                Wait-Until 180 {
                    $boot = & adb -s $Serial shell getprop sys.boot_completed 2>$null
                    $LASTEXITCODE -eq 0 -and $boot -eq '1'
                } 'Emulator boot did not complete'
                Invoke-TestAdb shell input keyevent 82
                Wait-Until 120 { Test-Notification $id } $expired
            }
            'Stop' {
                Invoke-TestAdb shell am force-stop $app
                Start-Sleep -Seconds 28
                if (Test-Notification $id) { throw 'Unexpected notification while force-stopped' }
                Start-Listva
                Wait-Until 45 { Test-Notification $id } $expired
            }
        }
        "$scenario PASS ($id)"
    } finally {
        if ($scenario -eq 'Doze') {
            Invoke-TestAdb shell dumpsys deviceidle unforce
            Invoke-TestAdb shell input keyevent 224
        }
        Invoke-Fixture clean $id
    }
}
