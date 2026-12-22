# MKV Track Extractor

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
