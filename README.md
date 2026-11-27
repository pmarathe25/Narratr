# Narratr

Narratr is an offline audiobook recorder and editor for Android 10 and later. Each project has a single timeline shared by its waveform, sections, review flags, previews and MP3 exports. A tempo edit keeps the original take. For example, 12 seconds at 0.8× plays for 15 seconds and moves subsequent sections three seconds later.

## Build and run

Open the project in Android Studio or use the Gradle wrapper with JDK 17, Android SDK Platform 35, NDK 27.0.12077973 and CMake 3.22.1. Set `ANDROID_HOME` or use the SDK location selected by Android Studio.

```sh
./gradlew assembleDebug
./gradlew installDebug
```

Run the JVM tests with `./gradlew testDebugUnitTest`. With a device or emulator connected, run `./gradlew connectedDebugAndroidTest`.

## Record and edit

Create a project, grant microphone permission and start recording. Choose **Open PDF** to switch to your reader. When external controls are unavailable, Narratr offers notification access here. The recording notification lets you pause, resume or finish, and you can also return to the app for controls. Choose **Floating controls** in the project menu to manage display-over-other-apps access. The floating panel appears while recording outside Narratr. The app, panel and notification all show the elapsed time for the current take. **Finish recording** saves the take. Recording again appends after the last edited frame.

Drag the waveform to scrub. If audio is playing, it resumes where you release. Pinch to zoom around your fingers, or slide two fingers together to pan. The zoom buttons work around the playhead. When zoomed in, the slider seeks through the whole audiobook. Use **Go to time** to enter an exact position.

Choose **Select range** and drag across a passage, or choose **Enter times** for precise boundaries. Preview a tempo change or record a replacement. A range with several speeds displays **Mixed speeds** until you choose one. A finished retake stays available for that passage until you use or discard it. Switch between **Sections** and **Flags** to navigate markers. The project menu holds undo, export and backup. Whole-book and section exports use the same mastering target and encode mono MP3 at 48 kHz and 128 kbps.

**Audio cleanup** runs RNNoise on the device to reduce background sound in speech. Adjust the strength, tap **Play preview**, and switch between **Original** and **Cleaned** while the passage plays. Both follow the same playhead and timeline edits. After applying cleanup, the editor offers the same switch during normal playback. Exports use the applied cleanup settings whichever version you last listened to.

For a steady fan or hum, place the playhead in the affected recording and choose **Record room noise**. Keep the microphone in place and stay quiet for five seconds. Preview the result, then choose **Apply cleanup** to save the sample and settings together. **Cancel** keeps the previously applied settings. Advanced settings include a rumble filter and the option to remove the sample. The source recordings are preserved. [RNNoise source and model](app/src/main/cpp/rnnoise)

## Google Drive backup

For a build distributed under your signing key, enable the **Google Drive API** and **Google Picker API** in a Google Cloud project. Configure the OAuth consent screen and an Android OAuth client for package `dev.narratr` and the SHA-1 fingerprint of the certificate signing the installed build. During OAuth testing, add the Google accounts that will use the picker as test users. Use `./gradlew signingReport` to find the debug fingerprint.

In **Backups**, enable automatic backups and choose the destination folder to queue all local audiobooks for upload over Wi-Fi. To recover a book, open the **Restore** tab, choose a source folder, then choose **Restore a copy**. This creates another editable library project. Browsing a restore folder leaves the automatic backup destination and queue alone. The picker requests the per-file Drive scope. Recording, editing and local export are available before connecting Drive.

[Google Drive Picker for Android](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker)

The [implementation plan](plans/unimplemented/narratr-for-android.md) includes the physical-phone, eight-hour editing, decoded MP3 and interrupted-backup acceptance checks.

## MP3 encoder

Narratr bundles LAME 3.100 as a shared library. The [encoder source](app/src/main/cpp/lame) and [license notices](app/src/main/assets/licenses) are included in this repository.

## CI and releases

GitHub Actions builds the app, checks lint, runs JVM tests and runs the instrumentation suite on Android 10 for pushes to `main` and pull requests.

To publish, update `versionCode` and `versionName` in `app/build.gradle.kts`, then push a tag matching the version name, such as `v1.0`. The Android workflow builds a universal APK and a smaller APK for each supported ABI, signs them with the release key, verifies their signatures and alignment, and publishes the full set with `SHA256SUMS` on [GitHub Releases](https://github.com/pmarathe25/Narratr/releases).

The signing job reads four repository Actions secrets. `NARRATR_KEYSTORE_BASE64` holds the base64-encoded keystore, `NARRATR_KEY_ALIAS` selects the key, and `NARRATR_STORE_PASSWORD` and `NARRATR_KEY_PASSWORD` unlock it. Keep a private backup of the original keystore for future updates.

Maintainers who keep the release key offline can also build the tagged commit with `./gradlew -PsplitApks=true :app:assembleRelease` and sign its outputs locally using `scripts/sign-apks.sh v1.0 app/build/outputs/apk/release dist`. That script reads `KEYSTORE_PATH`, `KEY_ALIAS`, `STORE_PASSWORD` and `KEY_PASSWORD`. With the Actions keystore secret unset, the workflow reads the five signed APKs from the root of a temporary `signed/v1.0` branch. Stage that branch before pushing the corresponding version tag. After publication it can be removed. Both signing paths verify the public certificate fingerprint in `.github/release-signer.sha256`, the embedded source revision, the package, the version and native architectures.
