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

In **Effects**, choose **Book**, **Section**, or **Selection**. The **Section** tab uses the chapter at the playhead. The list above the effects lets you jump between chapters. Drag across the ruler or use **Selection → New selection** to enter exact times. The range stays temporary while you listen, preview effects, cut, or record a take. Applying an effect or changing its switch saves the range. Tap its matching number in the selection list to revisit it. Solid FX bands indicate enabled effects, hollow bands indicate bypass, and dashed outlines show where another selection overrides an effect. Overlapping ranges occupy separate rows. Numbered flags identify section starts. Deleting a section marker or selection removes its scoped effects and keeps the audio. **Undo** restores the edit. Tap the waveform to seek, drag to pan, and pinch to zoom.

New recordings and imports start with automatic noise reduction, an 80 Hz rumble filter, and −19 LUFS normalization across the book. **Add effect** also offers a five-band graphic EQ, a speech compressor, a de-esser, pitch-preserving tempo, and output gain. Tap a row to adjust it, compare bypassed and processed playback, or remove it. Each switch retains its settings. Section settings override book settings, and passage settings override both. A matching effect displays **From book** or **From section**. Turning it off at a narrower scope bypasses it there. Removing an override restores the wider setting. Playback and MP3 export use the same effects.

An optional three-second room-tone sample helps noise reduction identify background sound. Skip sampling for a take, or turn off the prompt on the **Settings** page.

Tap the overlay icon beside **Record** to record over another app. Android asks for overlay permission the first time. During narration, tap the same icon to return to your reader with the floating controls. The floating strip remembers its position. **Finish** saves the take and returns to the audiobook. Its bookmark button marks a section, including while paused. You can also control the session from the foreground notification. On Android 13 and later, allow notifications to see it in the notification drawer.

After **Finish**, the waveform shows the whole book and the playhead moves to the start of the new recording. Press **Play** to listen. Select a passage and tap **Record take** to record an alternative. Expand the take marker to see the original and replacement waveforms. Tap a waveform to preview its take, then tap **Use** to make it active. **Record another** adds a version. **Cut** leaves a diamond at the edit point. Tap it and choose **Use Original** or another take to restore that passage. A finished take with zero audio stays available as an empty alternative. The previous take stays active until you choose another. The main waveform and MP3 export follow the active takes. Tap the bookmark-plus button beside **Undo** to mark a section at the playhead. Tap the chapter name above the waveform to open the **Section** tab. Tap a section to jump to its start. Use the pencil or trash icon to rename or delete it.

On **Export**, choose **Whole book** to save one MP3 or **One MP3 per section** to save numbered files in a folder. Tap a filename under **Last export** to open it in your audio player. Open **Settings → Drive backups** from the library, studio, or export page to choose or change the shared Drive folder and restore backups. When a book is open you can also back it up immediately.

An active or paused recording appears first in **Audiobooks**. While an MP3 is exporting, you can return to the library and work on another book. Reopen the exporting book to see progress or cancel. The app keeps each book’s latest successful export links for the session.

From **Audiobooks**, tap the trash icon or long-press a project and confirm **Delete** to remove its local recordings. Drive snapshots remain available for restore.

## Google Drive backup

In **Settings → Drive backups**, use **Save backup file** to save an editable `.narratr` backup, including the original audio and edit history. Choose **Drive** in Android’s file picker when it is available, or save to another location. To restore a backup as a new audiobook, use **Open backup file**. When you choose Drive, Android uses the Google account connected to its file picker.

### Set up automatic Drive backups

1. Create or select the app's Google Cloud project. Enable the **Google Drive API** and **Google Picker API** in that project.
2. In **Google Auth Platform**, configure the app name and support email. Select **External** to authorize personal Google accounts. Under **Data Access**, add `https://www.googleapis.com/auth/drive.file`. While the app is in testing, add the accounts that will use Drive under **Audience → Test users**.
3. Under **Clients**, create an **Android** OAuth client for package `dev.narratr` and the installed APK's signing certificate. Current GitHub release APKs use SHA-1 `1A:9A:87:B4:5E:43:3D:37:F1:6C:49:72:23:D5:EC:32:3A:C8:1F:FE`. For a debug build, use the certificate from `./gradlew signingReport`.

The Android OAuth registration applies to APKs already installed with the matching package and certificate. [Google's Android authorization setup](https://developer.android.com/identity/authorization)

In **Settings → Drive backups**, tap **Use Narratr Backups** to create or reopen a folder in My Drive, or **Choose Drive folder** to pick a different destination. Narratr uses a saved or sole available Google account. When Android hides account details, Google Play services resolves the account during authorization. You can be asked to choose between accounts, add one, or grant Drive access. Manual backups, Wi-Fi backups and restores reuse that account. **Reconnect** renews access to the saved folder if Google requires consent again. **Switch account** lets you choose another destination. The app requests the per-file Drive scope. Recording, editing and local export are available before connecting Drive. Restore creates another editable library project.

[Google Drive Picker for Android](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker)

The [implementation plan](plans/unimplemented/narratr-for-android.md) includes the physical-phone, eight-hour editing, decoded MP3 and interrupted-backup acceptance checks.

## MP3 encoder

Narratr bundles LAME 3.100 as a shared library. The [encoder source](app/src/main/cpp/lame) and [license notices](app/src/main/assets/licenses) are included in this repository.

## CI and releases

GitHub Actions builds the app, checks lint, runs JVM tests and runs the instrumentation suite on Android 10 for pushes to `main` and pull requests.

To publish, update `versionCode` and `versionName` in `app/build.gradle.kts`, then push a tag matching the version name, such as `v1.1`. The Android workflow builds a universal APK and a smaller APK for each supported ABI, signs them with the release key, verifies their signatures and alignment, and publishes the full set with `SHA256SUMS` on [GitHub Releases](https://github.com/pmarathe25/Narratr/releases).

The signing job reads four repository Actions secrets. `NARRATR_NEXT_KEYSTORE_BASE64` holds the base64-encoded keystore, `NARRATR_NEXT_KEY_ALIAS` selects the key, and `NARRATR_NEXT_STORE_PASSWORD` and `NARRATR_NEXT_KEY_PASSWORD` unlock it. Keep a private backup of the release keystore for future updates. To check the signing configuration, run the Android workflow with **Sign and verify the release APKs without publishing** enabled.

Maintainers who keep the release key offline can also build the tagged commit with `./gradlew -PsplitApks=true :app:assembleRelease` and sign its outputs locally using `scripts/sign-apks.sh v1.1 app/build/outputs/apk/release dist`. That script reads `KEYSTORE_PATH`, `KEY_ALIAS`, `STORE_PASSWORD` and `KEY_PASSWORD`. With the Actions keystore secret unset, the workflow reads the five signed APKs from the root of a temporary `signed/v1.1` branch. Stage that branch before pushing the corresponding version tag. After publication it can be removed. Both signing paths verify the public certificate fingerprint in `.github/release-signer.sha256`, the embedded source revision, the package, the version and native architectures.
