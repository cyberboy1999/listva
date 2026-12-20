# Run from the repository root after assembling the debug and test APKs.
param(
    [ValidateSet(33,34,35,36,37)][int[]]$Levels = @(33,34,35),
    [string]$Output = "release-artifacts/matrix",
    [switch]$FreshAppData
)
$ErrorActionPreference = 'Stop'
$sdk = "$HOME/AppData/Local/Android/Sdk"
$env:ANDROID_HOME=$sdk
$adb = "$sdk/platform-tools/adb.exe"
New-Item -ItemType Directory -Force $Output | Out-Null

function Close-EmulatorStartupAnr($serial, $outputFile) {
    $treePath = '/data/local/tmp/listva-avd-startup.xml'
    try {
        & $adb -s $serial shell uiautomator dump $treePath | Out-Null
        [xml]$tree = (& $adb -s $serial shell cat $treePath) -join "`n"
        $close = $tree.SelectSingleNode('//node[@package="android" and (@resource-id="android:id/aerr_close" or @text="Close app")]')
        if (!$close -or $close.bounds -notmatch '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') { return $false }
        & $adb -s $serial exec-out screencap -p > $outputFile
        $x = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
        $y = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
        & $adb -s $serial shell input tap $x $y
        return $LASTEXITCODE -eq 0
    } finally {
        & $adb -s $serial shell rm -f $treePath
    }
}

$failedLevels = @()
foreach($api in $Levels){
    $name = "Listva_API_$api"
    $port = 5562 + ($api - 33)*2
    if($api -eq 37){$name="Pixel_6a";$port=5560}
    $serial = "emulator-$port"
    $readOnly = if($api -eq 37 -or $FreshAppData){"-read-only"}else{""}
    if($api -ne 37 -and !(Test-Path "$sdk/system-images/android-$api/google_apis/x86_64/system.img")){throw "Missing Android $api"}
    if(!(Test-Path "$HOME/.android/avd/$name.ini")){
        'no' | & "$sdk/cmdline-tools/listva/bin/avdmanager.bat" create avd -n $name -k "system-images;android-$api;google_apis;x86_64" -d pixel_4
        if($LASTEXITCODE){throw "AVD $api"}
    }
    if((& $adb devices) -match "^$serial\s"){throw "Port $port already occupied"}
    Start-Process -WindowStyle Hidden -FilePath "$sdk/emulator/emulator.exe" -ArgumentList "-avd $name $readOnly -no-window -no-audio -no-snapshot -port $port -memory 4096 -cores 3 -gpu auto" -RedirectStandardOutput "$Output/emu$api.log" -RedirectStandardError "$Output/emu$api-error.log"
    try {
        for($i=0;$i -lt 100;$i++){
            Start-Sleep 3
            if(((& $adb devices) -match "^$serial\s+device") -and ((& $adb -s $serial shell getprop sys.boot_completed) -eq '1')){break}
        }
        if(((& $adb -s $serial shell getprop sys.boot_completed) -ne "1") -or ((& $adb -s $serial shell getprop ro.build.version.sdk) -ne "$api")){throw "Boot failed API $api"}
        & $adb -s $serial shell wm size 900x1800
        & $adb -s $serial shell wm density 360
        & $adb -s $serial shell input keyevent 82
        & $adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
        if($LASTEXITCODE){throw "App install failed on API $api"}
        if($FreshAppData){
            if((& $adb -s $serial shell getprop ro.hardware) -notin @('ranchu','goldfish')){throw "SDK emulator required"}
            $clear = & $adb -s $serial shell pm clear dev.listva.debug
            if($LASTEXITCODE -or $clear -notcontains 'Success'){throw "Could not clear Debug app data on API $api"}
        }
        & $adb -s $serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
        if($LASTEXITCODE){throw "Instrumentation install failed on API $api"}
        & $adb -s $serial shell am start -W -n dev.listva.debug/dev.listva.MainActivity
        $focus = $null
        $startupRecovery = $false
        for ($i = 0; $i -lt 10; $i++) {
            Start-Sleep 2
            $focus = & $adb -s $serial shell dumpsys window | Select-String 'mCurrentFocus'
            if ($focus -match 'u0 dev\.listva\.debug/dev\.listva\.MainActivity') { break }
            if ($FreshAppData -and !$startupRecovery -and
                $focus -match 'Application Not Responding: (com\.android\.systemui|com\.google\.android\.apps\.nexuslauncher)\}') {
                $startupRecovery = $true
                if (Close-EmulatorStartupAnr $serial "$Output/start-anr$api.png") {
                    & $adb -s $serial shell am start -W -n dev.listva.debug/dev.listva.MainActivity
                }
            }
        }
        $focus | Out-File "$Output/start-focus$api.log"
        if (!($focus -match 'u0 dev\.listva\.debug/dev\.listva\.MainActivity')) {
            throw "Listva is not the active window on API $api"
        }
        & $adb -s $serial shell am instrument -w dev.listva.debug.test/androidx.test.runner.AndroidJUnitRunner 2>&1 |
            Tee-Object -FilePath "$Output/tests$api.log" | Out-Null
        & $adb -s $serial logcat -d -s ListvaTest:I > "$Output/bench$api.log"
        Get-Content "$Output/tests$api.log" -Tail 6
        & $adb -s $serial logcat -d -s TestRunner:I AndroidRuntime:E > "$Output/runner$api.log"
        & $adb -s $serial logcat -b events -d -s am_anr am_crash > "$Output/events$api.log"
        if (Select-String -Quiet -Path "$Output/tests$api.log" -Pattern "^OK \("){
            $screens = "$Output/screens$api"
            New-Item -ItemType Directory -Force $screens | Out-Null
            & $adb -s $serial exec-out run-as dev.listva.debug tar -cf - -C files/screens . > "$Output/shots$api.tar"
            if($LASTEXITCODE -eq 0){tar -xf "$Output/shots$api.tar" -C $screens}
        } else {
            $failedLevels += $api
            & $adb -s $serial shell dumpsys window | Select-String 'mCurrentFocus|mFocusedApp' > "$Output/focus$api.log"
            if ($FreshAppData) {
                & $adb -s $serial exec-out screencap -p > "$Output/failure$api.png"
            }
        }
    } catch {
        $failedLevels += $api
        $_ | Out-String | Out-File "$Output/start-error$api.log"
        & $adb -s $serial logcat -b events -d -s am_anr am_crash > "$Output/events$api.log"
    } finally {
        & $adb -s $serial emu kill
    }
}
if($failedLevels){throw "Instrumentation failed on API $($failedLevels -join ', '). See $Output."}
