<p align="center"><img src="docs/logo.svg" width="112" alt=""></p>

# Audral Music Player

A music player for Android that plays folders, not a library. It opens folders on your phone and on
your own web server, and downloads whole folders before you go offline. In the spirit of
foobar2000: dense lists, a status line that says what is really playing, and nothing you didn't ask for.

<!-- gallery:start -->
<details>
<summary>All screens (9)</summary>

<table>
<tr><td align="center" valign="top"><img src="docs/screenshots/browse-sources.png" width="240" alt="Folders and servers"><br><sub>Folders and servers</sub></td><td align="center" valign="top"><img src="docs/screenshots/browse-folder.png" width="240" alt="A folder on a server, some of it downloaded"><br><sub>A folder on a server, some of it downloaded</sub></td><td align="center" valign="top"><img src="docs/screenshots/browse-selection.png" width="240" alt="Choosing what to take offline"><br><sub>Choosing what to take offline</sub></td></tr>
<tr><td align="center" valign="top"><img src="docs/screenshots/browse-empty.png" width="240" alt="First start"><br><sub>First start</sub></td><td align="center" valign="top"><img src="docs/screenshots/download-confirm.png" width="240" alt="What a download will take"><br><sub>What a download will take</sub></td><td align="center" valign="top"><img src="docs/screenshots/downloads.png" width="240" alt="Downloads"><br><sub>Downloads</sub></td></tr>
<tr><td align="center" valign="top"><img src="docs/screenshots/player.png" width="240" alt="Now playing, and the queue"><br><sub>Now playing, and the queue</sub></td><td align="center" valign="top"><img src="docs/screenshots/settings.png" width="240" alt="Settings"><br><sub>Settings</sub></td><td align="center" valign="top"><img src="docs/screenshots/server-editor.png" width="240" alt="A server"><br><sub>A server</sub></td></tr>
</table>
</details>
<!-- gallery:end -->

## What it does

- **Folders as they are.** No scan and no library: open a folder and tap a track to play it next,
  or hold to take whole folders.
- **Gapless FLAC and MP3**, 24-bit FLAC without cutting it to 16. WAV, AAC, Ogg Vorbis and Opus play
  too, as Android decodes them.
- **Your server, over HTTPS.** Any web server that shows a folder as a page of links: `rclone serve`,
  nginx's `autoindex`, Apache's `mod_autoindex`. With a username and password if it wants one.
- **Offline in bulk.** Hold to select folders, see how much it is and how much space is free, and
  download. It goes on with the screen off and resumes after a cut. Without a network the server's
  folders still open, and what you downloaded plays. Downloads are plain files in your music folder:
  move or delete them with any app.
- **A queue** to reorder, repeat or shuffle, that is still there after a restart.

It has no ads, accounts, analytics or trackers: see [PRIVACY.md](PRIVACY.md).

Not there: playlists, ReplayGain, cue sheets, tag editing, plain `http://` servers, and formats Android
doesn't decode, such as APE and WavPack.

## Install

Audral needs Android 14 or later. Releases will be on the
[releases page](https://github.com/zcecc22/audral/releases). Each comes with its SHA-256 and a
GitHub attestation of the commit it was built from, and can be rebuilt to the same bytes:

```sh
gh attestation verify audral-X.Y.Z.apk --repo zcecc22/audral
tools/reproduce.sh X.Y.Z
```

## Set up a server

In Settings, choose Add Server and give the address of a folder that opens as a list of files in a
browser. For example, with rclone behind a reverse proxy that adds HTTPS:

```sh
rclone serve http /srv/music --addr 127.0.0.1:8080 --read-only
```

rclone's and nginx's pages also give exact sizes, which is what the total before a download and the check
after it go by.

## Building

JDK 21 and the Android SDK (platform `android-37.2`, build-tools `37.0.0`), with `ANDROID_HOME` set:

```sh
./gradlew assembleDebug
```

`just check` runs what CI runs: build, unit tests, lint and `tools/check-invariants.sh`. The tests that
need real decoders run on an emulator: `tools/device-tests.sh`.

Every dependency is checked against `gradle/verification-metadata.xml`. After changing one, delete the
file's `<components>` and write them again from an empty Gradle home:

```sh
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --no-daemon --no-configuration-cache --write-verification-metadata sha256 \
    assembleDebug assembleRelease testDebugUnitTest lintDebug assembleDebugAndroidTest
```

Releases: [docs/RELEASING.md](docs/RELEASING.md). Security: [SECURITY.md](SECURITY.md).

## Licence

Copyright (C) 2026 Vincent Frentzel. [GPLv3](LICENSE). What it is built with is in [NOTICE](NOTICE).
Developed with the help of an AI coding assistant.
