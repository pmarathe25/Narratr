## Changes

- Automatic cleanup reduces persistent microphone hiss during continuous narration and when the microphone mutes between phrases. It leaves extra headroom in the upper frequencies to preserve soft consonants.
- Long recording sessions reuse waveform data as the take grows. Recovering a batch of chapter markers now sorts them once per edit revision and preserves their original numbering.
- Playback and MP3 export do less repeated work when reading cleaned audio. The library updates its recording timer once per second and keeps the active audiobook at the top.
- Import finds the first audio track the device can decode and tolerates missing file metadata. If a hardware decoder stalls, Narratr retries the same track with a software decoder when one is available.
- Canceling or failing a whole-book export during preparation now cleans up the empty document created by the Android file picker. Drive recovery can use an older intact copy when the newest backup of a missing book is damaged.

## Installation

Install the universal APK over Narratr 1.8.0, or choose the APK for your device’s architecture. Use the included `SHA256SUMS` to verify your download.
