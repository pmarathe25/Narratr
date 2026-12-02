# Narratr

Narratr is an offline audiobook recorder and editor for Android 10 and later. Each project has a single timeline shared by its waveform, sections, previews and MP3 exports. A tempo edit keeps the original take. For example, 12 seconds at 0.8× plays for 15 seconds and moves subsequent sections three seconds later.

## Build and run

Open the project in Android Studio or use the Gradle wrapper with JDK 17, Android SDK Platform 35, NDK 27.0.12077973 and CMake 3.22.1. Set `ANDROID_HOME` or use the SDK location selected by Android Studio.

```sh
./gradlew assembleDebug
./gradlew installDebug
```

Run the JVM tests with `./gradlew testDebugUnitTest`. With a device or emulator connected, run `./gradlew connectedDebugAndroidTest`.

### Automatic Hexagon acceleration

Standard builds include the Hexagon waveform module. On ARM64, Narratr checks for Qualcomm’s compute DSP in the background when loading a waveform overview longer than 90 seconds. A compatible device exposes `libcdsprpc.so` to Android apps and allows an unsigned FastRPC compute session. Narratr selects the DSP for full batches when the results match ARM64 NEON exactly and the median batch time is at least 10% lower without a slower worst trial. Pending checks, short batches and failed calls use the CPU.

Run the device test on a Snapdragon phone to check CPU and DSP results and measure an edited 120-second overview across two PCM chunks.

```sh
./gradlew :app:installDebug :app:installDebugAndroidTest
adb shell am instrument -w -e class dev.narratr.audio.HexagonWaveformTest \
  -e requireHexagon true -e requireSpeedup true dev.narratr.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s NarratrHexagonTest
```

The bundled module targets Hexagon v68 and was built with Clang and LLD 19.1.7. Ordinary Android builds use the bundled module. After changing the DSP kernel, regenerate it with a Clang toolchain that includes the Hexagon target, its resource headers, and LLD.

```sh
scripts/test-hexagon-waveform.sh /path/to/clang /path/to/qemu-hexagon
./gradlew -PhexagonClang=/path/to/clang :app:updateBundledHexagonModule
```

[Qualcomm Hexagon toolchain](https://github.com/qualcomm/toolchain_for_hexagon) · [Qualcomm FastRPC](https://github.com/qualcomm/fastrpc)

## Record and edit

Choose **Import audio** to open an existing recording, or **New audiobook** to record one. Import reads the first supported audio track into the studio’s 48 kHz mono working format. The original document stays untouched.

In **Effects**, choose **Book**, **Section**, or **Selection**. The **Section** tab uses the chapter at the playhead. Tap a section or saved range to move the playhead while keeping your scroll position. Drag across the time bar to select a range, or drag either end to adjust it. The start and end times appear on the bar. Applying an effect or changing its switch saves the range. Solid FX bands indicate enabled effects, hollow bands indicate effects are off, and dashed outlines show where another selection overrides an effect. Overlapping ranges occupy separate rows. Numbered flags identify section starts. Deleting a section marker or a saved range from its list removes its scoped effects and keeps the audio. Tap the waveform to seek, drag to pan, and pinch to zoom.

New recordings and imports start with automatic noise reduction, an 80 Hz rumble filter, and −19 LUFS normalization across the book. **Add effect** also offers a five-band graphic EQ, a speech compressor, a de-esser, pitch-preserving tempo, and output gain. Place the playhead on a passage, then tap an effect to compare **Play with effect** and **Play without effect** from the same timestamp. Each preview lasts up to 20 seconds within the active scope. The switch turns the effect on or off for the current scope and retains its settings. Section settings override book settings, and selection settings override both. Choose **Use book settings** or **Use section or book settings** to reset the override. Playback and MP3 export use the same effects. When a normalization scope exceeds one minute and has no full loudness measurement yet, playback estimates its level from three short excerpts. Export measures the full scope. Later playback uses that saved measurement. Narratr saves each take’s noise profile and caches processed passages as you listen or export. After reopening a book, you can adjust noise reduction using the saved profile or revisit a passage with its previous cleanup and tempo settings.

An optional three-second room-tone sample helps noise reduction learn steady sounds such as fans, microphone hiss, and high-pitched electronic whine. Record it with the same microphone and settings you’ll use for narration. If Narratr detects clipping or a strong change in sound, you can retake the sample or keep it. During narration, cleanup follows changes in hiss level as the microphone gain shifts. If your phone mutes the microphone between phrases, Narratr checks short gaps within phrases for hiss and verifies that it is also present under speech. Cleanup reduces hiss in frequency bands that match the measured noise and follows brief rises in broadband static. For very short crackles, it uses the audio immediately before and after the burst to repair the damaged samples. If you skip the sample, Narratr can learn from quiet parts of the take and estimate persistent hiss during continuous speech. Turn off the prompt on the **Settings** page.

Tap **Floating recording controls** above the waveform to switch out of Narratr and show the overlay. Grant display and microphone permissions when Android asks. With **Room tone before recording** enabled, use the noise icon to capture a three-second background sample from your reader. You can retake, discard, or use the sample, or skip straight to recording. The floating Record button starts a take for the selected audio or appends to the audiobook when there’s no selection. Tap the record button to resume, the bookmark button to mark a section, or **Finish** to save and return to the audiobook. You can also control the session or turn off the ready overlay from its notification. On Android 13 and later, allow notifications to see it in the notification drawer.

After **Finish**, the waveform shows the whole book and the playhead moves to the start of the new recording. With a selection, the bracketed play and record buttons play the selection or record an alternative for it. The scissors cut selected audio directly from the timeline. **Undo** restores the cut audio. With no selection, the record button appends to the audiobook.

Expand **Takes** beneath the waveform to see the versions at the playhead, starting with **Take 1**. Tap a waveform to hear up to three seconds of lead-in followed by the take. The row highlights when the take itself starts. Use **Use** to make a take active or the crossfade icon to adjust its joins. Re-select the passage and use Record to add a take. Narratr keeps at least one audible take per passage. If an active take overlaps another region, choose a different take before deleting it. **Undo** restores a deleted take. The main waveform and MP3 export follow the active take.

To correct part of a take, select audio within its region and tap Record. The new region shows which parent take it belongs to, such as **On Take 2**. Switching the parent take hides the correction. Switching back restores it. If a selection crosses region boundaries, choose an existing passage or an uncovered part of the selection, or adjust the range. Narratr shows the affected passages before switching a take in an existing crossing region.

Tap a saved range in the time bar to jump to its start and open the **Selection** tab. Use the bookmark-plus button beside **Undo** to mark a section at the playhead. The pencil and trash icons in the **Section** tab rename or delete the marker.

On **Export**, choose **Whole book** to save one MP3 or **One MP3 per section** to save numbered files in a folder. Tap a filename under **Last export** to open it in your audio player.

An active or paused recording appears first in **Audiobooks**. While an MP3 is exporting, you can return to the library and work on another book. Reopen the exporting book to see progress or cancel. The app keeps each book’s latest successful export links for the session.

Use the search icon on **Audiobooks** to find a title. Returning from the editor restores the library search and scroll position. Tap the trash icon or long-press a project and confirm **Delete** to remove its local recordings. The Drive backup stays in the selected folder. Audiobooks deleted on this device stay out of its automatic recovery.

## Google Drive backup

In **Settings → Drive backups**, tap **Choose Drive folder** to browse in Google's picker. If you already have the folder's link, tap **Use a folder link** to open the picker with that folder. Check the folder and account in Narratr, then tap **Use this folder**. For a quick setup, **Set up Narratr Backups in My Drive** creates or reuses a backup folder without opening the picker.

Narratr automatically backs up audiobooks over Wi-Fi and adds any missing audiobooks from the selected folder to the library. Backups include the original audio and edit history. Local audiobooks keep their existing edits. **Reconnect** renews access if Google asks for consent again.

Use **Settings → Backup files** to transfer an editable `.narratr` file separately through Android’s file picker. **Open backup file** adds a new copy to the library.

### Configure Google Cloud for your build

1. Create or select the app's Google Cloud project. Enable the **Google Drive API** and **Google Picker API** in that project.
2. In **Google Auth Platform**, configure the app name and support email. Select **External** to authorize personal Google accounts. Under **Data Access**, add `https://www.googleapis.com/auth/drive.file`. While the app is in testing, add the accounts that will use Drive under **Audience → Test users**.
3. Under **Clients**, create an **Android** OAuth client for package `dev.narratr` and the installed APK's signing certificate. Current GitHub release APKs use SHA-1 `1A:9A:87:B4:5E:43:3D:37:F1:6C:49:72:23:D5:EC:32:3A:C8:1F:FE`. For a debug build, use the certificate from `./gradlew signingReport`.

The Android OAuth registration applies to APKs already installed with the matching package and certificate. [Google's Android authorization setup](https://developer.android.com/identity/authorization)

[Google Drive Picker for Android](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker)

The [implementation plan](plans/unimplemented/narratr-for-android.md) includes the physical-phone, eight-hour editing, decoded MP3 and interrupted-backup acceptance checks.

## MP3 encoder

Narratr bundles LAME 3.100 as a shared library. The [encoder source](app/src/main/cpp/lame) and [license notices](app/src/main/assets/licenses) are included in this repository.

## Speech isolation

The **Noise reduction** effect defaults to **Auto**. It filters steady noise and adds DeepFilterNet3 when several parts of a take still contain broadband noise. A room tone recording gives more weight to the calibrated filter. Choose **Manual** to set the steady filter strength yourself, or **Speech isolation** to blend in the model regardless of what Auto detects. All modes run on the device for previews, playback, and export.

Narratr bundles the quantized DeepFilterNet3 model and native inference code from [Poise for Android](https://github.com/chabandou/poise-android/tree/2014cd0d06b2effa24b1ab1c95013f785f38dc80), based on [DeepFilterNet](https://github.com/Rikorose/DeepFilterNet). The ARM builds use NEON, with an integer dot-product kernel on ARM64 devices that advertise support for it. The [DeepFilterNet and Poise licenses](app/src/main/assets/licenses) ship with the app.

The steady-noise filter also uses the CPU's vector instructions for FFTs on Android. It uses NEON on ARM and SSE on x86. Narratr uses the Kotlin FFT when the native library is unavailable.

## CI and releases

GitHub Actions builds the app, checks lint, runs JVM tests and runs the instrumentation suite on Android 10 for pushes to `main` and pull requests.

To publish, update `versionCode` and `versionName` in `app/build.gradle.kts`, then push a tag matching the version name, such as `v1.1`. The Android workflow builds a universal APK and a smaller APK for each supported ABI, signs them with the release key, verifies their signatures and alignment, and publishes the full set with `SHA256SUMS` on [GitHub Releases](https://github.com/pmarathe25/Narratr/releases).

The signing job reads four repository Actions secrets. `NARRATR_NEXT_KEYSTORE_BASE64` holds the base64-encoded keystore, `NARRATR_NEXT_KEY_ALIAS` selects the key, and `NARRATR_NEXT_STORE_PASSWORD` and `NARRATR_NEXT_KEY_PASSWORD` unlock it. Keep a private backup of the release keystore for future updates. To check the signing configuration, run the Android workflow with **Sign and verify the release APKs without publishing** enabled.

Maintainers who keep the release key offline can also build the tagged commit with `./gradlew -PsplitApks=true :app:assembleRelease` and sign its outputs locally using `scripts/sign-apks.sh v1.1 app/build/outputs/apk/release dist`. That script reads `KEYSTORE_PATH`, `KEY_ALIAS`, `STORE_PASSWORD` and `KEY_PASSWORD`. With the Actions keystore secret unset, the workflow reads the five signed APKs from the root of a temporary `signed/v1.1` branch. Stage that branch before pushing the corresponding version tag. After publication it can be removed. Both signing paths verify the public certificate fingerprint in `.github/release-signer.sha256`, the embedded source revision, the package, the version and native architectures.
