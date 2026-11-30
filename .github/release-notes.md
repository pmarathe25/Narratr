## Changes

- Waveform toolbar buttons keep the same size as actions appear or wrap on narrow screens. Tapping the visible marker for a very short take now puts the playhead inside that take.
- Chapter renames reuse the cached waveform. Take previews refresh fewer controls during playback, and effect edits on split tracks search for boundaries with less work.
- Very short playback ranges can finish even when they contain less audio than the Android output buffer.
- Imports of 48 kHz mono PCM copy samples directly. Narratr verifies that every imported chunk is present before adding the audiobook to the library.
- Discarding a saved take now schedules a Drive backup update. Backup file saves prepare the replacement before writing over an existing document.

## Installation

Install the universal APK over Narratr 1.7.6, or choose the APK for your device’s architecture. Download checksums are included in `SHA256SUMS`.
