param(
    [ValidatePattern('^emulator-\d+$')][string]$Serial = 'emulator-5568',
    [string]$Output = 'release-artifacts/candidate/restore-interruption'
)
$ErrorActionPreference = 'Stop'
$app = 'dev.listva.debug'
$runner = "$app.test/androidx.test.runner.AndroidJUnitRunner"
$class = 'dev.listva.RestoreInterruptionFixture'
$prefix = "run-as $app sh -c"
$adb = (Get-Command adb).Source
New-Item -ItemType Directory -Force $Output | Out-Null
if((& $adb -s $Serial shell getprop ro.hardware) -notin @('ranchu','goldfish')){
    throw 'SDK emulator required'
}

function Invoke-RestorePhase([string]$Phase) {
    $result = & $adb -s $Serial shell am instrument -w -e class $class -e restoreInterruption $Phase $runner
    $result | Set-Content "$Output/$Phase.log"
    if($LASTEXITCODE -or -not ($result -match '^OK \(1 test\)')){
        throw "Restore phase $Phase failed. See $Output/$Phase.log"
    }
}

Invoke-RestorePhase prepare
& $adb -s $Serial shell "$prefix 'mkfifo cache/restore-interruption/interrupted.fifo'"
if($LASTEXITCODE){throw 'Unable to create fixture pipe'}

$restore = $null
$writer = $null
try {
    $restore = Start-Process -FilePath $adb -WindowStyle Hidden -PassThru -ArgumentList (
        "-s $Serial shell am instrument -w -e class $class -e restoreInterruption interrupt $runner"
    ) -RedirectStandardOutput "$Output/interrupt.log" -RedirectStandardError "$Output/interrupt-error.log"
    $writerCommand = "$prefix 'exec 3>cache/restore-interruption/interrupted.fifo; head -c 400000 cache/restore-interruption/complete.lsv >&3; sleep 40'"
    $writer = Start-Process -FilePath $adb -WindowStyle Hidden -PassThru -ArgumentList (
        "-s $Serial shell " + [char]34 + $writerCommand + [char]34
    ) -RedirectStandardOutput "$Output/writer.log" -RedirectStandardError "$Output/writer-error.log"
    $staged = $false
    for($i=0;$i -lt 25;$i++){
        Start-Sleep 1
        if($restore.HasExited){throw 'Restore exited before the process interruption'}
        $observed = & $adb -s $Serial shell ($prefix + ' ''for f in files/restore-*/*; do if [ -s "$f" ]; then echo staged; fi; done''')
        if($observed -contains 'staged'){$staged=$true;break}
    }
    if(!$staged){throw 'No partially written attachment observed'}
    & $adb -s $Serial shell am force-stop $app
    if($LASTEXITCODE){throw 'Could not stop the fixture process'}
    if(!$restore.WaitForExit(15000)){throw 'Instrumented restore remained active'}
} finally {
    if($null -ne $restore -and !$restore.HasExited){Stop-Process -Id $restore.Id}
    if($null -ne $writer -and !$writer.HasExited){Stop-Process -Id $writer.Id}
}

Invoke-RestorePhase verify
'PASS: observed staged bytes, stopped the restore process, and verified clean retry.' | Tee-Object "$Output/result.log"
