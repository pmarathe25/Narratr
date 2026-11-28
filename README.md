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

Create a project, grant microphone permission and start recording before switching to your PDF reader. The foreground notification provides session controls. On Android 13 and later, allow notifications to see them in the notification drawer. Grant display-over-other-apps access to use the floating recording strip. Drag it anywhere over your PDF. It remembers its position. Tap the bookmark with a plus to mark a section. The strip briefly shows the saved section and its audiobook timestamp, including while paused. Finishing the session saves the take. Continue recording appends after the last edited frame.

The waveform follows the microphone as you record. Tap **+ Section** to mark the current frame. Tap or drag the waveform to scrub, and pinch with two fingers to zoom or pan. During recording, **Back to live** returns to the microphone position. To edit a passage, hold briefly and drag across the waveform, or choose **Set range** from the project tools menu. You can then preview a tempo change or record a replacement. Tempo is relative to the source recording. Sections, flags and the saved playhead follow the edited audio. Export either the whole book or its sections to a location selected through Android's file picker. Both use the same mastering target and encode mono MP3 at 48 kHz and 128 kbps.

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
