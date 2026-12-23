param([string]$Exe)
$ErrorActionPreference = 'Stop'
$folder = Join-Path $PSScriptRoot 'obj/test outputs'
New-Item -Type Directory $folder -Force | Out-Null
Copy-Item "$PSScriptRoot/tests/*" $folder -Force
$p = Start-Process $Exe -ArgumentList "--self-test `"$folder`"" -PassThru
if (!$p.WaitForExit(90000)) { $p.Kill(); throw 'Test timed out' }
if ($p.ExitCode -ne 0) {
    Get-Content "$folder/failure.txt"
    throw 'App test failed'
}
$ff = "$PSScriptRoot/obj/tools/ffmpeg-9.1-essentials_build/bin/ffmpeg.exe"
function Get-AudioHash($file,$mapping) {
    $result = & $ff -v error -i "$folder/$file" -map $mapping -c copy -f hash -
    if ($LASTEXITCODE -or !$result) { throw "Failed to hash $file" }
    return $result
}
foreach ($i in 1,2) {
    if ((Get-AudioHash 'two-audio.mp4' "0:$i") -ne (Get-AudioHash "two-audio.mp4-$i.m4a" '0:a:0')) { throw 'MP4 audio mismatch' }
}
if ((Get-AudioHash 'with-subtitle.mkv' '0:a:0') -ne (Get-AudioHash 'with-subtitle.mkv-1.mka' '0:a:0')) { throw 'MKV audio mismatch' }
$srt = Get-Content "$folder/with-subtitle.mkv-2.srt" -Raw -Encoding utf8
if (!$srt.Contains('你好, Albert!') -or !$srt.Contains('00:00:00,223 --> 00:00:01,023')) { throw 'Subtitle conversion failed' }
Write-Host 'Windows UI, track selection, cancellation, audio hashes and SRT verified.'
