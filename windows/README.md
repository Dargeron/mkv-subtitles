# MKV Track Extractor for Windows

The portable x64 app runs on Windows 10 or 11 with .NET Framework 4.8 or newer. No separate FFmpeg installation, administrator access or network connection is needed. The executable is unsigned.

1. Run the EXE. Drag one MKV or MP4 onto the window or click **Open video**.
2. Click a track. Choose an extension from **Save as type** and save.
3. Keep the app open until it reports the saved filename. You can minimize it or let the display turn off. Manual sleep and shutdown interrupt processing.

The app copies one audio stream without re-encoding. MP4 defaults to M4A. Choose MKA if a codec doesn't fit M4A. MKV audio uses MKA. Select SRT for plain text or keep ASS, SSA, VTT or MKS for richer formatting. Image subtitles can be exported as MKS, or SUP for PGS. There is no OCR. Support depends on the FFmpeg demuxer and output format.

Allow about 220 MB of temporary space for the bundled tools and enough space on the destination drive for the new file. The app removes the tools on normal exit. A cancelled export leaves the previous destination intact.

## Building and testing

On x64 Windows with PowerShell 7 and the .NET 8 SDK or later, run `pwsh -File windows/build.ps1` from the repository root. The build verifies the upstream archive, embeds the tools, launches the WPF interface, opens both synthetic test videos and checks exported audio packet hashes, SRT timing, Unicode text and cancellation. The EXE and SHA-256 checksum are written to `dist`.

## Third-party software

The app starts unmodified ffmpeg.exe and ffprobe.exe as separate processes. The bundled [Gyan FFmpeg 9.1 Essentials build](https://github.com/GyanD/codexffmpeg/releases/tag/9.1) includes the [GPL v3 license](https://www.gnu.org/licenses/gpl-3.0.html), also embedded in the EXE. [FFmpeg source at 74e4393595](https://github.com/FFmpeg/FFmpeg/tree/74e4393595) · [Source archive](https://github.com/FFmpeg/FFmpeg/archive/74e4393595.tar.gz) · [Builder and library information](https://www.gyan.dev/ffmpeg/builds/). See the original archive's README.txt for the build configuration.
