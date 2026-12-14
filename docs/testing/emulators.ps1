# Run from the repository root after assembling the debug and test APKs.
param([int[]]$Levels = @(33,34,35))
$ErrorActionPreference = 'Stop'
$sdk = "$HOME/AppData/Local/Android/Sdk"
$env:ANDROID_HOME=$sdk
$adb = "$sdk/platform-tools/adb.exe"
foreach($api in $Levels){
    $name = "Listva_API_$api"
    $port = 5562 + ($api - 33)*2
    $serial = "emulator-$port"
    if(!(Test-Path "$sdk/system-images/android-$api/google_apis/x86_64/system.img")){throw "Missing Android $api"}
    if(!(Test-Path "$HOME/.android/avd/$name.ini")){
        'no' | & "$sdk/cmdline-tools/listva/bin/avdmanager.bat" create avd -n $name -k "system-images;android-$api;google_apis;x86_64" -d pixel_4
        if($LASTEXITCODE){throw "AVD $api"}
    }
    if((& $adb devices) -match "^$serial\s"){throw "Port $port already occupied"}
    Start-Process -WindowStyle Hidden -FilePath "$sdk/emulator/emulator.exe" -ArgumentList "-avd $name -no-window -no-audio -no-snapshot -port $port -memory 2048 -cores 3 -gpu auto" -RedirectStandardOutput "$PWD/emu$api.log" -RedirectStandardError "$PWD/emu$api-error.log"
    for($i=0;$i -lt 100;$i++){
        Start-Sleep 3
        if(((& $adb devices) -match "^$serial\s+device") -and ((& $adb -s $serial shell getprop sys.boot_completed) -eq '1')){break}
    }
    if((& $adb -s $serial shell getprop ro.build.version.sdk) -ne "$api"){throw "Boot failed API $api"}
    & $adb -s $serial shell wm size 900x1800
    & $adb -s $serial shell wm density 360
    & $adb -s $serial shell input keyevent 82
    & $adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
    & $adb -s $serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    & $adb -s $serial shell am start -W -n dev.listva.debug/dev.listva.MainActivity
    & $adb -s $serial shell input keyevent 4
    & $adb -s $serial shell am instrument -w dev.listva.debug.test/androidx.test.runner.AndroidJUnitRunner > "tests$api.log"
    & $adb -s $serial logcat -d -s ListvaTest:I > "bench$api.log"
    Get-Content "tests$api.log" -Tail 6
    New-Item -ItemType Directory -Force "release-artifacts/screens$port" | Out-Null
    & $adb -s $serial exec-out run-as dev.listva.debug tar -cf - -C files/screens . > "private/shots$port.tar"
    tar -xf "private/shots$port.tar" -C "release-artifacts/screens$port"
    if (Select-String -Quiet -Path "tests$api.log" -Pattern "^OK \("){ & $adb -s $serial emu kill }
}

