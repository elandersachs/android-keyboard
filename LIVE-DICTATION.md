# Live dictation (this fork)

This is FUTO Keyboard with one change: the voice panel types while you speak
and corrects itself as you go, instead of transcribing after you stop.
Everything else (swipe typing, layouts, settings) is upstream FUTO, untouched.

## What happens when you tap the mic

Two speech models run on the phone at the same time. Nothing leaves the device.

- A streaming model puts words on screen about half a second behind your voice.
- At each pause, a stronger model re-reads the phrase you just finished, using
  your word list, and replaces that phrase's text while you keep talking.

The whole dictation stays underlined until you stop, so any part can still be
corrected. Tapping stop waits for the last correction, then commits the text.

## Files it needs on the phone

In `Android/data/<app id>/files/live-dictation/`:

| File         | What it is                                                      |
|--------------|-----------------------------------------------------------------|
| `live.gguf`  | Streaming model (Nemotron Speech Streaming EN 0.6B)             |
| `final.gguf` | Correction model (Parakeet TDT 0.6B v2)                         |
| `words.txt`  | One word or phrase per line to prefer: names, places, drugs     |

Words in the keyboard's personal dictionary are used as well, ahead of
`words.txt`. Without the two model files the keyboard falls back to FUTO's own
built-in voice input, and says so in the log.

## Where the code is

| Path                                                        | Role                                   |
|-------------------------------------------------------------|----------------------------------------|
| `voiceinput-shared/src/main/java/.../live/LiveDictation.kt` | The dictation itself; start here       |
| `voiceinput-shared/src/main/java/.../live/LiveDictationModels.kt` | Finds and loads the files above  |
| `voiceinput-shared/src/main/cpp/`                           | Bridge to the speech engine            |
| `voiceinput-shared/.../AudioRecognizer.kt`                  | Upstream recorder, with the hand-off   |

The speech engine is transcribe.cpp, downloaded at build time at a pinned
commit (see `voiceinput-shared/src/main/cpp/CMakeLists.txt`).

Other differences from upstream: arm64 only, and "pause other audio while
dictating" is off by default so music keeps playing.

## Diagnosing

Everything is logged under the tag `LiveDictation`: which models loaded and how
long that took, how far the streaming model is behind the microphone at each
pause, how long each correction took and whether it changed the text.

## Building

1. `git submodule update --init`, then `git lfs pull` inside
   `java/assets/futo-swipe` (the swipe models; the build refuses to start
   while they are still placeholders).
2. Put the signing key next to `build.gradle` as `keystore.properties` and
   `sachs-keyboard.jks`. They are not in Git; the copies are on Server 4 under
   `/persist/work/sachs-keyboard/signing/`.
3. `./gradlew assembleUnstableRelease`. Use the release build on a phone: the
   debug build runs the keyboard's own code unoptimised and feels slow.

## Putting the model files on a phone

Files pushed from a computer (adb, the Federation's push tool) arrive owned by
the phone's shell user, and the keyboard cannot open them until they are made
readable to everyone: `chmod 664` on the three files. The log says so plainly
when this is the problem.
