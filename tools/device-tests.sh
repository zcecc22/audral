#!/usr/bin/env bash
# The device tests, on the connected emulator (never a phone with real data: the test run uninstalls
# the app afterwards, and its servers and queue with it). Needs python3, flac and lame.
#
# 1. Makes the audio the tests decode (known samples, encoded by the reference encoders) and a
#    certificate for the server they download from.
# 2. app/src/androidTest against the debug build.
# 3. ShrunkSmokeTest against the R8 build.
set -euo pipefail
cd "$(dirname "$0")/.."

[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]] \
    || { echo "not an emulator: refusing to run, this uninstalls Audral" >&2; exit 1; }

tools/make-test-audio.sh app/src/androidTest/assets

# For the download test's own HTTPS server, on the emulator itself. A new one each time, and worth
# nothing elsewhere. In the older format, as Android can't be counted on to read Java's present one.
certificate=app/src/androidTest/assets/server.p12
rm -f "$certificate"
keytool -J-Dkeystore.pkcs12.legacy -genkeypair -alias server -keyalg RSA -keysize 2048 -dname CN=localhost \
    -ext san=dns:localhost -startdate -1d -validity 30 -storetype PKCS12 -storepass audral -keystore "$certificate" 2>/dev/null

adb logcat -b crash -c || true
crashes() { adb logcat -d -b crash | tail -n 80; exit 1; }
./gradlew --no-daemon connectedDebugAndroidTest || crashes

./gradlew --no-daemon connectedReleaseAndroidTest -Paudral.testShrunk -Paudral.debugSigned \
    -Pandroid.testInstrumentationRunnerArguments.class=xyz.frentzel.audral.playback.ShrunkSmokeTest || crashes

# A skipped test passes too: the shrunk build must really have played something.
find app/build/outputs/androidTest-results -name '*.xml' -exec grep -hE '<testsuite |<testcase |<skipped' {} + || true
