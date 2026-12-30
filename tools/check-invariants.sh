#!/usr/bin/env bash
set -euo pipefail

# Usage: check-invariants.sh
#
# Every check scans the working tree, so it takes no arguments: run it from the repository root
# (the gate, CI, the release workflow and the pre-commit hook all do).

main=app/src/main

# scan PATTERN PATH...: matches outside comments.
scan() {
    local pattern=$1; shift
    grep -rnE "$pattern" "$@" 2>/dev/null | grep -vE '^[^:]*:[0-9]+:\s*(\*|//|/\*.*\*/\s*$)' || true
}

fail_on() {
    local message=$1 found=$2
    if [[ -n "$found" ]]; then
        echo "$found" >&2
        echo "$message" >&2
        exit 1
    fi
}

# Few libraries, on purpose: the platform decodes, plays, stores and downloads.
fail_on "library above: Audral uses the platform for playback, HTTP and storage" \
    "$(scan 'jitpack\.io|media3|exoplayer|okhttp|retrofit|androidx\.room|"androidx\.work' \
        settings.gradle.kts app/build.gradle.kts gradle/libs.versions.toml)"

fail_on "banned API above: destroys the database (servers, queue, downloads)" \
    "$(scan 'deleteDatabase|DROP TABLE|fallbackToDestructiveMigration' $main)"

# The server's password travels in every request: HTTPS only, with the system's certificate checks.
fail_on "above: allows cleartext HTTP or weakens TLS" \
    "$(scan 'usesCleartextTraffic|cleartextTrafficPermitted|networkSecurityConfig|X509TrustManager|HostnameVerifier|setHostnameVerifier' $main)"

# Android's decoders sit behind playback/port: only playback/platform names them.
fail_on "platform audio class above, outside playback/platform/: go through playback/port" \
    "$(scan '\bandroid\.media\.(MediaExtractor|MediaCodec|MediaFormat|AudioTrack|MediaMetadataRetriever)\b' $main/java \
        | grep -v '/playback/platform/' || true)"

# Dialogs use ui/design's AlertDialog: Material's sets the body in dim_0, under 3:1 on bg_1.
fail_on "Material AlertDialog above: use xyz.frentzel.audral.ui.design.AlertDialog" \
    "$(scan 'import androidx\.compose\.material3\.(Basic)?AlertDialog$' $main/java)"

# Colours come from ui/design/Selenized.kt via the theme; a literal anywhere else drifts from the
# palette.
fail_on "colour literal above: take it from ui/design/Selenized.kt" \
    "$(scan 'Color\(0x|\b0x[0-9A-Fa-f]{8}(\.toInt\(\))?\b|android\.graphics\.Color\.[A-Z]+\b' $main/java \
        | grep -v '/ui/design/Selenized\.kt:' || true)"

# A field that takes a secret keeps its window out of screenshots (ui/design/WindowProtection.kt).
unprotected=$(grep -rlE 'PasswordVisualTransformation\(\)|SecureTextField\(' $main/java \
    | xargs -r grep -LE '^\s*(SecureWindow\(\)|secure = )' || true)
fail_on "secret field above without SecureWindow() or a dialog's secure" "$unprotected"
