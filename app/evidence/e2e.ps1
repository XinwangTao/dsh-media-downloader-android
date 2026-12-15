# android-app/app/evidence/e2e.ps1
# 端到端验收：用 ACTION_SEND 把链接送进 App（本机键注入被 ROM 禁止，tap/dump 正常），
# 再 tap「解析」→ tap「下载选中档位」→ 等 /sdcard/Download 落地。
# 设备序列号走 tools/android/device.ps1，绝不硬编码。
param(
    [Parameter(Mandatory = $true)][string]$Payload,
    [int]$TimeoutSec = 45
)
$ErrorActionPreference = 'Stop'
$ws = Resolve-Path "$PSScriptRoot\..\..\.."
$adb = 'D:\android-sdk\platform-tools\adb.exe'
$serial = & "$ws\tools\android\device.ps1" -Quiet
if (-not $serial) { throw 'no device' }

function A { & $adb -s $serial @args }
function Ui {
    A shell uiautomator dump /sdcard/ui.xml | Out-Null
    return ((A shell cat /sdcard/ui.xml) -join "`n")
}
function Tap-Id($id) {
    for ($k = 1; $k -le 4; $k++) {
        $xml = Ui
        $m = [regex]::Match($xml, "resource-id=`"com.shortvideo.downloader:id/$id`"[^>]*bounds=`"\[(\d+),(\d+)\]\[(\d+),(\d+)\]`"")
        if ($m.Success) {
            A shell "input tap $([int](([int]$m.Groups[1].Value+[int]$m.Groups[3].Value)/2)) $([int](([int]$m.Groups[2].Value+[int]$m.Groups[4].Value)/2))" | Out-Null
            return $true
        }
        Start-Sleep -Milliseconds 400
    }
    return $false
}
function Front {
    if (((A shell "dumpsys window | grep mCurrentFocus") -join '') -notmatch 'com\.shortvideo\.downloader') {
        A shell input keyevent KEYCODE_HOME | Out-Null
        Start-Sleep -Milliseconds 350
        A shell am start -n com.shortvideo.downloader/.MainActivity | Out-Null
        Start-Sleep -Seconds 2
    }
}

A shell am force-stop com.shortvideo.downloader
A shell input keyevent KEYCODE_HOME | Out-Null
Start-Sleep -Milliseconds 400
A shell "am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '$Payload' -n com.shortvideo.downloader/.MainActivity" | Out-Null
Start-Sleep -Seconds 3

Front
$xml = Ui
$node = ([regex]::Matches($xml, '<node[^>]*>') | Where-Object { $_.Value -match 'id/input_url' } | Select-Object -First 1).Value
$field = ([regex]::Match($node, 'text="([^"]*)"')).Groups[1].Value
Write-Output "field=$field"

Front
if (-not (Tap-Id 'button_resolve')) { throw 'resolve button not found' }
$resolved = $false
for ($i = 1; $i -le 16; $i++) {
    Start-Sleep -Milliseconds 900
    $xml = Ui
    if ($xml -match 'text="Download (MP|Photo)') { $resolved = $true; break }
    if ($xml -match 'id/state_error' -and $xml -notmatch 'id/state_skeleton') { break }
}
$meta = ([regex]::Matches($xml, '<node[^>]*id/meta_line[^>]*>') | Select-Object -First 1).Value
$metaText = ([regex]::Match($meta, 'text="([^"]*)"')).Groups[1].Value
$labels = (([regex]::Matches($xml, 'text="(Download (?:MP|Photo)[^"]*)"') | ForEach-Object { $_.Groups[1].Value }) -join ' | ')
Write-Output "meta=$metaText"
Write-Output "labels=$labels"
if (-not $resolved) {
    $err = ([regex]::Matches($xml, '<node[^>]*id/error_(code|message)[^>]*>') | ForEach-Object { ([regex]::Match($_.Value, 'text="([^"]*)"')).Groups[1].Value }) -join ' / '
    Write-Output "RESOLVE-FAILED: $err"
    exit 2
}

# Snapshot what is already in Download/: the device's owner keeps unrelated
# media there, so "a file exists" proves nothing. Only a NEW file counts.
$before = @((A shell "ls /sdcard/Download/") | ForEach-Object { $_.Trim() } | Where-Object { $_ })
Write-Output "before_count=$($before.Count)"

Front
if (-not (Tap-Id 'button_download')) { throw 'download button not found' }
for ($i = 1; $i -le $TimeoutSec; $i++) {
    Start-Sleep -Seconds 1
    $now = @((A shell "ls /sdcard/Download/") | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $new = $now | Where-Object { $before -notcontains $_ }
    if ($new) {
        $detail = (A shell "ls -l /sdcard/Download/") -join "`n"
        Write-Output "landed_at_s=$i"
        Write-Output "new_files=$($new -join ',')"
        $detail -split "`n" | Where-Object { $line = $_; $new | Where-Object { $line -match [regex]::Escape($_) } }
        exit 0
    }
}
Write-Output 'LAND-TIMEOUT'
exit 3
