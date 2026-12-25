# MKV Track Extractor

## Windows 10 / 11 · x64

The linked build below comes from the first Windows release. The source in this repository has since changed (colours, language names, language tags in saved files), and those changes have not been built or run on Windows yet.

[Download the portable Windows app (ZIP)](https://nightly.link/Dargeron/mkv-subtitles/actions/runs/51277723651/Windows-x64.zip) · [GitHub Actions download (sign-in)](https://github.com/Dargeron/mkv-subtitles/actions/runs/51277723651/artifacts/17639895018) · [Windows build and format details](windows/README.md)

Extract the ZIP and run **MKV-Track-Extractor-Windows-x64.exe**. Drop an MKV or MP4 onto the window, click an audio or subtitle track, then choose **Save as type**. Works offline with bundled FFmpeg. The app is unsigned.

This tested build is available through March 22, 2027. For a new build, run the [Windows portable workflow](https://github.com/Dargeron/mkv-subtitles/actions/workflows/windows.yml) and download Windows-x64.

EXE SHA-256 `0fcfd3379f9f220787a7c31f54beee2bd17fb974f4d6a81c7a7582699d362efc`

## Android

[Download the latest APK](https://github.com/Dargeron/mkv-subtitles/releases/latest/download/MKV-Track-Extractor.apk). Uninstall any earlier version first, because releases have different signatures.

Open an MKV or MP4 on Android 8.0 or later. The app lists its audio and subtitle tracks. Tap one to save it, or mark several and save them together in a folder. Nothing leaves the device, and the app has no network permission.

| Track | Saved as |
| --- | --- |
| MKV audio | `.mka`, the original encoded audio, including surround and lossless formats |
| MP4 audio | `.m4a`, without re-encoding, if Android can write the codec to that format |
| SubRip, ASS, SSA, WebVTT | `.srt`, the original format, or `.mks` |
| Blu-ray PGS | `.sup` (images), or `.mks` |
| Other subtitle tracks, such as DVD VobSub and DVB | `.mks` |

SRT keeps the words and their timing. The original format also keeps styling, positions and karaoke. `.mks` is an exact copy of the track, with attached fonts, in a Matroska file. Image subtitles stay images. The choice is above the list of subtitles and applies to all of them.

### How it finds tracks quickly

- If the file has an index of its subtitles and totals to check it against, as files from mkvmerge do, the app reads only the subtitle blocks. It uses the index only if following it leads to exactly as many frames as the file says there are, and if a sample of clusters read in full agrees with it.
- Otherwise it reads every block header and skips the video data between them. For files with a high bit rate, several threads share the work. This finds every line, with or without an index.
- Any number of marked tracks from an MKV is saved in one pass through the file.

If the storage provider only delivers a stream, the app makes a temporary copy first.

### What it remembers

The open video, the marked tracks, the subtitle format and the last result are still there after a rotation or after Android ends the app. A save goes on while the app is in the background or the screen is off. If Android ends the app during a save, the app offers to continue it, starting again with the tracks that were not finished. Files saved in a folder are called `.part` until they are complete.

A video that is only partly downloaded can be opened. The app says so, and saves its tracks up to where the file ends. If a file is damaged in the middle, saving stops with an error, so that no subtitles go missing unnoticed.

### Building

JDK 17 or later, Gradle 8.9 or later and Android SDK 35:

```
gradle testDebugUnitTest assembleRelease
```

With the environment variables `APPS_KEYSTORE` (a PKCS12 file), `APPS_KEYSTORE_PASSWORD` and `APPS_KEY_ALIAS`, all builds are signed with that key, so that Android can update the app in place. Without them, builds use the local debug key. GitHub signs releases with the secret `APPS_SIGNING` if it is set, and with a throwaway key otherwise; see [AGENTS.md](AGENTS.md).

The tests build unusual and damaged Matroska files, compare results with ffmpeg if it is installed, and show the real screens with Robolectric. Add `-Dmkv.shots=FOLDER` to save pictures of them.

The container code follows [RFC 9559](https://www.rfc-editor.org/rfc/rfc9559.html) and the [Matroska subtitle mappings](https://www.matroska.org/technical/subtitles.html). The typeface is [Archivo](https://github.com/Omnibus-Type/Archivo), used under the [SIL Open Font License](app/src/main/assets/licences/Archivo-OFL.txt).
