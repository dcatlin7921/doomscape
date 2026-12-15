#!/usr/bin/env bash
# Compare the entire staged runtime with the pinned bot commit, including modes.
set -euo pipefail
cd "$(dirname "$0")/.."
bot="${1:-../doombot-evolution}"
pin=$(cat BOT_REVISION)
[[ "$pin" =~ ^[0-9a-f]{40}$ ]] || { echo 'Expected a full commit ID in BOT_REVISION' >&2; exit 1; }
expected=$(git -C "$bot" rev-parse --verify "$pin:runtime")
actual=$(git write-tree --prefix=runtime/)
if [[ "$expected" != "$actual" ]] || ! git diff --quiet -- runtime BOT_REVISION ||
   [[ -n "$(git ls-files --others --exclude-standard -- runtime)" ]]; then
    echo 'Runtime mismatch. Review and stage the complete runtime and BOT_REVISION.' >&2
    exit 1
fi
echo "Matched DoomBot $pin (runtime $actual)"
