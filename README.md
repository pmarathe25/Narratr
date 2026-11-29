# Narratr

Narratr is an offline audiobook recorder and editor for Android 10 and later. Each project has a single timeline shared by its waveform, sections, previews and MP3 exports. A tempo edit keeps the original take. For example, 12 seconds at 0.8× plays for 15 seconds and moves subsequent sections three seconds later.

## Build and run

Open the project in Android Studio or use the Gradle wrapper with JDK 17, Android SDK Platform 35, NDK 27.0.12077973 and CMake 3.22.1. Set `ANDROID_HOME` or use the SDK location selected by Android Studio.

```sh
./gradlew assembleDebug
./gradlew installDebug
```

Run the JVM tests with `./gradlew testDebugUnitTest`. With a device or emulator connected, run `./gradlew connectedDebugAndroidTest`.

## Record and edit

Choose **Import audio** to open an existing recording, or **New audiobook** to record one. Import reads the first supported audio track into the studio’s 48 kHz mono working format. The original document stays untouched.

In **Effects**, choose **Book**, **Section**, or **Selection**. Drag across the ruler to select a passage, or tap **Selection** to enter exact times or revisit an edited passage. Tap the waveform to seek, drag to pan, and pinch to zoom.

Use **Add effect** for noise reduction, rumble filtering, pitch-preserving tempo, loudness normalization, or output gain. Tap a row to adjust it, compare bypassed and processed playback, or remove it. Each switch retains its settings. Section settings override book settings, and passage settings override both. Removing an override restores the wider setting. Playback and MP3 export use the same effects.

An optional three-second room-tone sample helps noise reduction identify background sound. Skip sampling for a take, or turn off the prompt on the **Settings** page.

Tap the overlay icon beside **Record** to record over another app. Android asks for overlay permission the first time. During narration, tap the same icon to return to your reader with the floating controls. The floating strip remembers its position. **Finish** saves the take and returns to the audiobook. Its bookmark button marks a section, including while paused. You can also control the session from the foreground notification. On Android 13 and later, allow notifications to see it in the notification drawer.

After **Finish**, tap **Review take** to jump to the start of the recording, then press **Play**. Select a range to **Replace** or **Cut** it. Open the section switcher above the waveform to jump to a chapter, rename it, or add a marker.

On **Export**, choose **Whole book** to save one MP3 or **One MP3 per section** to save numbered files in a folder. Tap a filename under **Last export** to open it in your audio player. Open **Settings → Drive backups** to back up or restore a project.

An active or paused recording appears first in **Audiobooks**. While an MP3 is exporting, you can return to the library and work on another book. Reopen the exporting book to see progress or cancel. The app keeps each book’s latest successful export links for the session.

From **Audiobooks**, tap the trash icon or long-press a project and confirm **Delete** to remove its local recordings. Drive snapshots remain available for restore.

## Google Drive backup

For a build distributed under your signing key, enable the **Google Drive API** and **Google Picker API** in a Google Cloud project. Configure the OAuth consent screen and an Android OAuth client for package `dev.narratr` and the SHA-1 fingerprint of the certificate signing the installed build. During OAuth testing, add the Google accounts that will use the picker as test users. Use `./gradlew signingReport` to find the debug fingerprint.

On the device, sign in through the folder picker and choose the Drive folder for snapshots. The app requests the per-file Drive scope. Recording, editing and local export are available before connecting Drive. Restore creates another editable library project.

[Google Drive Picker for Android](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker)

The [implementation plan](plans/unimplemented/narratr-for-android.md) includes the physical-phone, eight-hour editing, decoded MP3 and interrupted-backup acceptance checks.

## MP3 encoder

Narratr bundles LAME 3.100 as a shared library. The [encoder source](app/src/main/cpp/lame) and [license notices](app/src/main/assets/licenses) are included in this repository.

## CI and releases

GitHub Actions builds the app, checks lint, runs JVM tests and runs the instrumentation suite on Android 10 for pushes to `main` and pull requests.

To publish, update `versionCode` and `versionName` in `app/build.gradle.kts`, then push a tag matching the version name, such as `v1.1`. The Android workflow builds a universal APK and a smaller APK for each supported ABI, signs them with the release key, verifies their signatures and alignment, and publishes the full set with `SHA256SUMS` on [GitHub Releases](https://github.com/pmarathe25/Narratr/releases).

The signing job reads four repository Actions secrets. `NARRATR_NEXT_KEYSTORE_BASE64` holds the base64-encoded keystore, `NARRATR_NEXT_KEY_ALIAS` selects the key, and `NARRATR_NEXT_STORE_PASSWORD` and `NARRATR_NEXT_KEY_PASSWORD` unlock it. Keep a private backup of the release keystore for future updates. To check the signing configuration, run the Android workflow with **Sign and verify the release APKs without publishing** enabled.

Maintainers who keep the release key offline can also build the tagged commit with `./gradlew -PsplitApks=true :app:assembleRelease` and sign its outputs locally using `scripts/sign-apks.sh v1.1 app/build/outputs/apk/release dist`. That script reads `KEYSTORE_PATH`, `KEY_ALIAS`, `STORE_PASSWORD` and `KEY_PASSWORD`. With the Actions keystore secret unset, the workflow reads the five signed APKs from the root of a temporary `signed/v1.1` branch. Stage that branch before pushing the corresponding version tag. After publication it can be removed. Both signing paths verify the public certificate fingerprint in `.github/release-signer.sha256`, the embedded source revision, the package, the version and native architectures.
