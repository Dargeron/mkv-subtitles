# MKV Track Extractor

## Windows 10 / 11 · x64

[Download the portable Windows app (ZIP)](https://nightly.link/Dargeron/mkv-subtitles/actions/runs/51277723651/Windows-x64.zip) · [GitHub Actions download (sign-in)](https://github.com/Dargeron/mkv-subtitles/actions/runs/51277723651/artifacts/17639895018) · [Windows build and format details](windows/README.md)

Extract the ZIP and run **MKV-Track-Extractor-Windows-x64.exe**. Drop an MKV or MP4 onto the window, click an audio or subtitle track, then choose **Save as type**. Works offline with bundled FFmpeg. The app is unsigned.

This tested build is available through March 22, 2027. For a new build, run the [Windows portable workflow](https://github.com/Dargeron/mkv-subtitles/actions/workflows/windows.yml) and download Windows-x64.

EXE SHA-256 `0fcfd3379f9f220787a7c31f54beee2bd17fb974f4d6a81c7a7582699d362efc`

## Android

[Download the v1.3 APK](https://raw.githubusercontent.com/Dargeron/mkv-subtitles/apk/v1.3/MKV-Track-Extractor-v1.3.apk)

Open an MKV or MP4 on Android 8.0 or later. Tap an audio or subtitle track, choose the export format when prompted, and save it with Android's file picker. The app works offline and streams from local files without loading the whole movie into memory. If a document provider supplies a sequential stream, the app stages a temporary local copy.

Opening and exporting run in an Android foreground service. You can rotate the device, switch apps or turn off the screen while the operation continues. Allow notifications to see progress and cancel an active job from the notification.

| Track | Output |
| --- | --- |
| MKV audio | `.mka` (original encoded audio, including surround or lossless formats) |
| MP4 audio | Audio-only `.m4a` (copied without re-encoding when Android can mux the codec) |
| SubRip, ASS, SSA, WebVTT | `.srt`, original text format, or lossless `.mks` |
| Blu-ray PGS | Image-based `.sup`, or lossless `.mks` |
| Other subtitle tracks, including DVD VobSub and DVB | Lossless `.mks` (subtitle-only Matroska) |

SubRip conversion keeps the text and timing. Use the original format to keep effects such as styling, positioning, and karaoke. Image-based subtitles stay as images. Text and PGS export supports uncompressed tracks, header stripping, and zlib. The Matroska option preserves the original encoded track for codecs or content encodings that lack a standalone exporter.

Build with JDK 17, Gradle 8.9 and Android SDK 35 using `gradle assembleDebug`. GitHub Actions publishes a signed debug APK as a build artifact.

The container implementation follows [RFC 9559](https://www.rfc-editor.org/rfc/rfc9559.html) and the [Matroska subtitle mappings](https://www.matroska.org/technical/subtitles.html).
