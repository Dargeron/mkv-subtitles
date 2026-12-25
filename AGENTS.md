# MKV Track Extractor: notes for AI agents

An Android app that saves audio and subtitle tracks from MKV and MP4 files. `windows/` holds a separate Windows program. It belongs to Dargeron, who uses it on an Android tablet and is not a programmer. Explain things to him plainly, and give him direct links.

## Publish a new version

GitHub builds, signs and publishes the app. You do not need the signing key, a token or permission to create releases.

1. Work on a branch, never directly on `main`.
2. In `app/build.gradle`, raise `versionName` (such as `2.0` to `2.1`) and add 1 to `versionCode`.
3. Write `release-notes/<versionName>.md` for the user: what is new, what was fixed, what he has to do.
4. Push the branch and open a pull request. **Test and build** (`build.yml`) must pass.
5. Merge only when Dargeron says so. Merging publishes: these repositories are public.
6. **Publish release** (`release.yml`) then tests, signs and publishes. It takes some minutes. Check that it passed.
7. Give him this link, which always leads to the newest version:
   https://github.com/Dargeron/mkv-subtitles/releases/latest/download/MKV-Track-Extractor.apk

A merge that does not raise `versionName` publishes nothing, which is fine for documentation.

### If it does not publish

- *Signed with the wrong key* and *APPS_SIGNING is set, but it is not the right key*: the secret was pasted wrongly. Only Dargeron can replace it.
- *versionCode must be higher*: Android refuses an older number. Raise it.
- Creating releases, pushing tags or reading secrets directly may be refused in your session. That is expected. Use the steps above. The earlier releases, made with ChatGPT, were also published by a workflow and not by the assistant itself.

### The signature

Dargeron chose on 25 December 2026 to publish with throwaway signatures, so that he has nothing to set up. So **every new version means uninstalling the old one, which deletes the app's data**. Tell him that each time, and what to save first.

The way out is ready: if he adds the repository secret `APPS_SIGNING` (he has the value; never ask for it in a chat), releases get the permanent signature, and later versions update in place. The job **signing-key** in **Test and build** shows whether it is set and correct. The first version after that still needs one uninstall.

### Never

- Change the application id (`com.dargeron.mkvtracks`) or the certificate in `release.yml`.
- Commit a keystore or a password.

## Build and test

Gradle 8.9, JDK 17, Android SDK 35.

```
gradle testDebugUnitTest lintDebug   # needs ffmpeg on the PATH for the comparison tests
gradle assembleRelease
```

The APK of a pull request has a throwaway signature. It is for trying a change on a clean device and cannot update the installed app.

## Where things are

- `Matroska`, `EbmlReader`, `ClusterWalker`: the MKV parser. `BlockFinder` and `CueIndex` decide whether the index can be trusted.
- `TrackSaver`, `SubtitleWriter`, `MkvWriter`: the output formats.
- `ExtractionService`, `ExtractionSession`, `SessionStore`: the job, and what survives when Android closes the app.
- `MainActivity`, `TrackTable`: the screen.
- `windows/`: C# and WPF, built by `windows.yml`. The releases here are for the Android app only.

## Take care

- A subtitle file that silently lacks lines is the worst failure. The index is only used when it can be verified; otherwise every block is read. Keep it that way.
- The source in `windows/` has changed since the build that the README links, and has not been run on Windows.
- Rotation, screen off and Android closing the app must not lose anything. Long work belongs in the service, with its progress saved.
- Say what was tested and what was not. Version 2.0 was built without a device.
