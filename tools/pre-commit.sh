#!/usr/bin/env bash
# Runs before every commit once `just hooks` has linked it.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
tools/check-invariants.sh
if type -P gitleaks >/dev/null; then
    gitleaks git --staged --no-banner
else
    echo "no gitleaks here: staged files were not searched for secrets" >&2
fi
