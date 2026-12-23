$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$zip = 'ffmpeg.zip'
if (!(Test-Path $zip)) {
    Invoke-WebRequest 'https://github.com/GyanD/codexffmpeg/releases/download/9.1/ffmpeg-9.1-essentials_build.zip' -OutFile $zip
}
if ((Get-FileHash $zip).Hash -ne 'b9bbbb3acece000cbeec994f856649354e52c773807841e78908374b24d658fd') { throw 'Unexpected FFmpeg archive' }
Expand-Archive $zip -DestinationPath obj/tools -Force
$tools = 'obj/tools/ffmpeg-9.1-essentials_build'
& "$tools/bin/ffmpeg.exe" -version
if ($LASTEXITCODE) { throw 'FFmpeg validation failed' }
if (!(Test-Path 'Extractor.csproj')) { throw 'Missing project' }
Compress-Archive -Path "$tools/bin/ffmpeg.exe","$tools/bin/ffprobe.exe","$tools/LICENSE" -DestinationPath obj/media.zip -Force
dotnet build Extractor.csproj -c Release
if ($LASTEXITCODE) { throw 'Build failed' }
$exe = 'bin/Release/net48/MKV-Track-Extractor.exe'
& ./test.ps1 (Resolve-Path $exe).Path
New-Item -Type Directory -Path ../dist -Force | Out-Null
$name = 'MKV-Track-Extractor-Windows-x64.exe'
Copy-Item $exe "../dist/$name"
"$((Get-FileHash $exe).Hash.ToLower())  $name" | Set-Content "../dist/$name.sha256" -Encoding ascii
