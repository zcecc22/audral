# Audral Music Player

Android folder player: `xyz.frentzel.audral`, GPLv3, Kotlin and Compose. README.md says what it does.

## Rules

- **Never commit, tag or push.** The user signs with a hardware key. Leave changes in the working tree and
  propose a conventional commit message. Never read or print signing passwords.
- **No code from Shellwave.** `../caret` is a fork of it. Before copying a file from there, check
  `git log --follow` and `git blame -w -C -C`: only what Vincent alone wrote may come over.
- **Few libraries.** Compose, activity, core and coroutines. The platform does playback, HTTP, storage and jobs.
- Comments say why, in plain words. No comment that repeats the code.

## The gate, before calling anything done

```sh
export ANDROID_HOME=/opt/android-sdk
./gradlew assembleDebug testDebugUnitTest lintDebug compileDebugAndroidTestKotlin && tools/check-invariants.sh
./gradlew assembleRelease -Paudral.debugSigned    # after touching rules, resources or dependencies
tools/screenshots.sh                              # after touching a screen; then look at the pictures
```

`tools/check-invariants.sh` holds the rules a grep can check, each with its reason; change its test with it.
There is no adb on the development machine: `src/androidTest` runs in CI (`tools/device-tests.sh`).

After changing a dependency, regenerate `gradle/verification-metadata.xml` (README, "Building").

## Layout (`app/src/main/java/xyz/frentzel/audral/`)

- `AppContainer`: all objects, wired by hand.
- `source/`: `Library` is the way in. `Location` is a source and an unescaped path. `IndexParser` reads servers'
  pages; `StreamCache` fetches a track whole while it plays; `Http` follows redirects only within the origin, as the
  password goes with every request.
- `playback/`: `PlaybackEngine` is one thread that never blocks; `TrackReader` decodes ahead on another. Two tracks of the
  same format go into one output, which is what makes them gapless. `port/` is what the engine sees, `platform/` is Android.
  FLAC of more than 16 bits goes through `FlacFrames` and the codec: Android's extractor cuts it to 16.
  `Player` is the app's side, `PlaybackService` the system's.
- `download/`: `DownloadManager` plans and queues, `DownloadJob` is Android's job, `DownloadRunner` fetches,
  `DocumentStore` writes. A file is `.part` until it is whole. The download list is only history: what is on the phone is
  looked up in the music folders each time (`Library.onPhone`), as the user moves and deletes files with other apps.
- `core/`: database (SQLite; integrity is in the schema), preferences, Keystore, network state.
- `feature/`: a screen each, split into one that knows the container and a `...Content` that takes only state, for tests.
- `ui/design/`: Selenized Dark. Colours only from `Selenized.kt`; figures in `MachineText`; the app's own `AlertDialog`.

## Decided with the user

Android's own decoders, not Media3. HTTPS folder pages, not WebDAV. Folders through the system picker, no storage permission.
Downloads go only to a music folder, chosen in Settings if there are several, and over any network: no "wait for Wi-Fi".
A tap queues a track after the current one. No Wi-Fi lock.
Not in version 1: playlists, ReplayGain, cue sheets, bit-perfect USB output. The user's music is FLAC and MP3.

## Open checks

Only a real phone and server can tell:

- [ ] The real server: Test Connection, folders with odd names, seeking in a long track.
- [ ] An album that runs through, gapless, as FLAC and as MP3.
- [ ] Bluetooth and lock screen buttons, a phone call, pulling out headphones.
- [ ] A long session with the screen off, on Wi-Fi and on mobile data.
- [ ] A bulk download with the screen off, then airplane mode: hours long, on an SD card, on a real network. `BulkDownloadTest` does a short one on the emulator.
