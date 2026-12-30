#!/usr/bin/env bash
set -euo pipefail

repo=$(mktemp -d)
trap 'rm -rf "$repo"' EXIT
cp "$(dirname "$0")/check-invariants.sh" "$repo/"
cd "$repo"
src=app/src/main/java
mkdir -p $src gradle
echo 'class A' > $src/A.kt
touch settings.gradle.kts app/build.gradle.kts gradle/libs.versions.toml

check() {
    local desc="$1" want="$2" got=0
    ./check-invariants.sh >/dev/null 2>&1 || got=$?
    [[ "$got" == "$want" ]] || { echo "FAIL: $desc (want $want, got $got)" >&2; exit 1; }
    echo "ok: $desc"
}
# with DESC WANT FILE TEXT: the check's result with TEXT in FILE, which is then removed.
with() {
    mkdir -p "$(dirname "$3")"
    printf '%s\n' "$4" > "$3"
    check "$1" "$2"
    rm "$3"
}

check "clean tree" 0
with "a JitPack repository" 1 settings.gradle.kts 'maven("https://jitpack.io")'
with "Media3" 1 gradle/libs.versions.toml 'media3 = "1.11.2"'
with "OkHttp" 1 app/build.gradle.kts 'implementation("com.squareup.okhttp3:okhttp:5")'
with "a database deleted, with a trailing comment" 1 $src/B.kt 'context.deleteDatabase(NAME) // `gone`'
with "a mention in KDoc" 0 $src/B.kt ' * never `deleteDatabase`'
with "cleartext HTTP" 1 app/src/main/AndroidManifest.xml 'android:usesCleartextTraffic="true"'
with "own certificate checks" 1 $src/B.kt 'object : X509TrustManager {}'
with "a decoder outside playback/platform" 1 $src/ui/B.kt 'import android.media.MediaCodec'
with "a decoder inside playback/platform" 0 $src/playback/platform/B.kt 'import android.media.MediaCodec'
with "Material's dialog" 1 $src/B.kt 'import androidx.compose.material3.AlertDialog'
with "colour literal outside Selenized.kt" 1 $src/B.kt 'val c = Color(0xFF103C48)'
with "ARGB integer literal outside Selenized.kt" 1 $src/B.kt 'fun f(color: Int = 0x662196F3) {}'
with "colour literal inside Selenized.kt" 0 $src/ui/design/Selenized.kt 'val c = Color(0xFF103C48)'
with "secret field in an unprotected window" 1 $src/B.kt 'TextField(visualTransformation = PasswordVisualTransformation())'
with "secret field in a protected window" 0 $src/B.kt 'TextField(visualTransformation = PasswordVisualTransformation())
    SecureWindow()'

echo "all tests passed"
