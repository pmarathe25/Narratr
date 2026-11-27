# Narratr for Android

Each audiobook is one continuous, editable timeline. You can record it over several days, correct a sentence, or slow down a difficult explanation while preserving your voice’s pitch. For example, changing a 12-second passage to **0.8×** makes it 15 seconds long. Later narration and section starts move three seconds later, and both MP3 export modes use the new timing.

## 1. Record and organize the book

- Create a project, start a recording session in Narratr, then open the PDF in your preferred reader. A microphone foreground service keeps recording while the reader is open or the screen is locked. A movable overlay shows recording state and provides **Pause/Resume**, **New section**, and **Finish session**. The recording notification provides the same controls when the overlay is unavailable. [Android microphone foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone)
- Pausing adds no silence. Finishing saves the take and releases the microphone. **Continue recording** always appends at the end of the book. If a call takes the microphone or storage runs low, save recoverable audio and show where recording stopped.
- Give each project a continuous waveform, a section list, and a saved listening position. Start the first section at zero. Add a section silently while recording, tap the playhead during review, or enter a start timestamp. Each section ends where the next begins. Separate review flags let you mark mistakes during a full listen and return to them afterward.

## 2. Edit pace, correct mistakes, and clean the recording

- **Change tempo.** Select a waveform range and tap **Tempo**. Use a slider for fine adjustment, show the original and proposed durations, and preview the passage with a few seconds of surrounding narration. Use **0.5×–2.0×** as the initial range, with **1.0×** restoring the recorded pace. Apply the change only when accepted.
- **Keep edits reversible.** Store the tempo against the selected source audio and preserve the original take. Applying another rate sets the new rate relative to the original, so repeated adjustments are predictable. Markers inside the selection follow their audio, and later markers shift by the duration change. Update the waveform, section timestamps, review flags, and saved listening position together. Undo restores the prior timing.
- **Retake a passage.** Select the mistake, hear a lead-in, then record the replacement at a natural pace. Preview both joins, match the replacement’s level to nearby speech, and use short, adjustable crossfades. Accept, retry, or cancel. A fresh take starts at 1.0× and can receive its own tempo edit. Longer or shorter replacements shift later audio and markers automatically.
- **Clean and master.** Offer adjustable rumble and steady-noise reduction, with an optional room-tone sample per session and an original/cleaned comparison. After retakes and tempo edits, normalize the assembled book for consistent listening. Start with a mono preset of **−19 LUFS integrated** and a **−2 dBTP ceiling**.

## 3. Render, export, and back up

- Build for Android 10 and newer using Kotlin, Jetpack Compose, `AudioRecord`, and Room. Store lossless takes in recoverable chunks and use 64-bit sample positions. Use one streaming renderer for editor playback, previews, and exports. Apply pitch-preserving tempo processing with Media3’s `SonicAudioProcessor`, keeping pitch at 1.0. Carry processing across storage chunk boundaries so a file split cannot introduce a pause mid-word. [Android Media3 audio processor](https://developer.android.com/reference/androidx/media3/common/audio/SonicAudioProcessor)
- Offer **Whole book** and **One MP3 per section**, with ordered names such as `001 - Introduction.mp3`. Encode the edited timeline with bundled LAME at 48 kHz mono and 128 kbps by default. Split section exports at their edited timestamps and use the same book-wide mastering settings for both modes. [Android media format support](https://developer.android.com/media/platform/supported-formats) · [LAME MP3 encoder](https://lame.sourceforge.io/)
- Let the narrator choose a Google Drive folder once. Queue automatic backups on Wi-Fi after recording or editing and offer **Back up now**. Back up original takes, replacements, tempo settings, markers, and cleanup settings. Publish each snapshot after its audio uploads complete so an interruption preserves the previous backup. Restore into a separate editable project. Recording, editing, and export work offline. [Google Drive folder selection](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker) · [Resumable uploads](https://developers.google.com/workspace/drive/api/guides/manage-uploads)

## 4. Build order and acceptance checks

| Milestone | Acceptance check |
|---|---|
| Recording and recovery | On physical phones, turn PDF pages, lock the screen, mark a section, interrupt recording with a call, and resume the project the next day. Verify saved audio and marker positions. |
| Timeline and editing | On an eight-hour project, apply 0.8× to a 12-second passage spanning two storage chunks. Verify the 15-second result, preserved pitch, smooth joins, and three-second shift downstream. Repeat across a section boundary, make a retake, then undo and verify the original timing. |
| Mastering and MP3 | Listen for clipped consonants, pitch changes, and clicks at edit boundaries. Decode both export modes and verify loudness, section order, and that each section starts on the same word heard in the editor. |
| Drive recovery | Interrupt a backup, resume it, and restore on a fresh installation. Verify that the restored book sounds the same, that a tempo edit can still be changed or reset, and that recording can continue at the end. |
