set shell := ["bash", "-euo", "pipefail", "-c"]

_list:
    @just --list --unsorted

# The gate: build, unit tests, lint, invariants
check:
    ./gradlew assembleDebug testDebugUnitTest lintDebug
    tools/check-invariants.sh

# The shrunk build, signed with the debug key: for a test device, never to give away
shrunk:
    ./gradlew assembleRelease -Paudral.debugSigned

# Render the screens into docs/screenshots and the README
screenshots:
    tools/screenshots.sh

# Check invariants and look for secrets before every commit
hooks:
    ln -sf ../../tools/pre-commit.sh .git/hooks/pre-commit
