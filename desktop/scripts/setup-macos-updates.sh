#!/usr/bin/env bash
# One-time release-owner setup. Never invoked by packaging or CI.
set -euo pipefail
cd "$(dirname "$0")/../.."
repo=github.com/Robertg761/Kleer
secret=KLEER_SPARKLE_PRIVATE_KEY
pin=scripts/kleer-macos.pub
account=app.kleer.desktop

if [[ -e "$pin" ]]; then
  echo "Kleer already has a public key. Keep the matching signing key for future releases." >&2
  exit 1
fi
names="$(gh secret list --repo "$repo" --json name --jq '.[].name')"
if grep -Fxq "$secret" <<< "$names"; then
  echo "$secret already exists. Restore the matching public key instead of replacing the secret." >&2
  exit 1
fi
desktop/scripts/prepare-sparkle.sh
keys=desktop/build/sparkle/distribution/bin/generate_keys
"$keys" --account "$account"
public="$("$keys" --account "$account" -p)"
[[ "$public" =~ ^[A-Za-z0-9+/]{43}=$ ]]

umask 077
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
"$keys" --account "$account" -x "$work/key"
[[ $(wc -c < "$work/key") -eq 44 ]] || { echo "Expected a new-format Sparkle key" >&2; exit 1; }
gh secret set "$secret" --repo "$repo" < "$work/key"
printf '%s\n' "$public" > "$pin"
echo "Commit $pin with the updater. Keep the signing key in Keychain and back it up securely."
