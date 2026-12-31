#!/usr/bin/env bash
# Usage: make-test-audio.sh FOLDER
#
# One continuous tone, cut into two tracks and encoded with flac and lame: a gap, an overlap or a
# lost sample where the tracks join shows as a break in the tone. Not committed: the device tests
# make it (tools/device-tests.sh).
set -euo pipefail
out=$1
mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

python3 - "$work" <<'PY'
import math, struct, sys, wave
RATE, CUT, TOTAL = 44100, 100_001, 200_003  # odd, so no encoder's frame size divides them
def write(name, first, last, width):
    peak = (1 << (8 * width - 1)) * 0.5
    data = bytearray()
    for n in range(first, last):
        sample = round(peak * math.sin(2 * math.pi * 441 * n / RATE))
        data += struct.pack("<i", sample)[:width] * 2
    with wave.open(f"{sys.argv[1]}/{name}.wav", "wb") as f:
        f.setnchannels(2); f.setsampwidth(width); f.setframerate(RATE); f.writeframes(bytes(data))
write("a16", 0, CUT, 2); write("b16", CUT, TOTAL, 2); write("a24", 0, CUT, 3)
PY
for name in a16 b16 a24; do flac --silent --force -o "$out/$name.flac" "$work/$name.wav"; done
# Stored rather than compressed, in the biggest frames there are.
flac --silent --force --lax -b 16384 -l 0 --disable-fixed-subframes --no-mid-side -o "$out/a24-big.flac" "$work/a24.wav"
for name in a16 b16; do lame --quiet -V0 "$work/$name.wav" "$out/$name.mp3"; done
