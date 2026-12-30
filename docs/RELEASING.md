# Releasing Audral

Releases are built, signed and published by GitHub Actions
([`.github/workflows/release.yml`](../.github/workflows/release.yml)) when a signed version tag is
pushed to GitHub.

```sh
git tag -s v0.2.0 -m "Audral 0.2.0"
git push github v0.2.0
```

## What the workflow does

Two jobs. `build` runs Gradle, the dependencies and the tests, and has no secrets and no write
access. `publish` has both, and runs only `apksigner`, `gh`, GitHub's own actions and scripts from
`tools/`.

`build`:

1. Checks that the tag is `vMAJOR.MINOR.PATCH` (a `0.x` version is published as a prerelease) and
   signed by a key in [`.github/release-signers`](../.github/release-signers). To sign tags with
   another key, add its public half there first.
2. Runs the invariant check, the unit tests and lint. Every dependency is checked against
   `gradle/verification-metadata.xml` on the way; a missing or wrong checksum stops the release
   before anything is built. If a release fails there after a dependency change, regenerate that
   file from an empty Gradle home (see the README's "Building") and tag the fix as the next patch
   version.
3. Builds the APK, unsigned, with `-Paudral.versionName=0.2.0`. The versionCode comes from the tag:
   `major*1000000 + minor*1000 + patch`. Nothing in the repository holds a version; local builds
   are `0.0.0-dev`.

`publish`:

4. Signs the APK with the key in the `AUDRAL_RELEASE_*` repository secrets, checks that signing
   changed nothing else, and checks the certificate against the `AUDRAL_CERT_SHA256` repository
   variable, so a wrong key fails the release instead of shipping. (Without the variable it only
   warns.)
5. Has GitHub attest which commit and workflow built it.
6. Publishes `audral-0.2.0.apk` and its `.sha256` on the release page, with GitHub's generated
   notes, the certificate fingerprint and how to check the APK.

A pushed `v*` tag can't be moved or deleted (a repository rule), so a release that failed is fixed
under the next version number.

## Checking a release

`tools/reproduce.sh 0.2.0` builds the tag again and compares it with the published APK. It needs the
same JDK and SDK versions as CI. CI's `reproducible` job builds every push twice, in different
folders, repeats the shrinking step (R8) five times, and fails if any differ.

## The signing key

`tools/gen-signing-key.sh` creates the key once (by default in `~/.local/share/audral-signing/`) and
prints the secrets and the variable to add to the repository:

| Name | Kind |
|---|---|
| `AUDRAL_RELEASE_KEYSTORE_BASE64` | secret: the keystore, base64 |
| `AUDRAL_RELEASE_STORE_PASSWORD` | secret |
| `AUDRAL_RELEASE_KEY_ALIAS` | secret |
| `AUDRAL_RELEASE_KEY_PASSWORD` | secret |
| `AUDRAL_CERT_SHA256` | variable: the certificate's SHA-256 |

The key must never change once a release is out: Android refuses to update an app signed with a
different key, so users would have to uninstall, losing their servers and queue. Back it up.

## Building a release locally

Gradle never signs a release: only the workflow does. To try the shrunk build on a test device,
`just shrunk` signs it with the debug key. Never give that APK to anyone.
