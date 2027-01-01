#!/bin/bash
# tools/publish.sh <run id>: signs the app of that build here, with a key that is never on GitHub, and publishes it.
set -euo pipefail
cd "$(dirname "$0")/.."
key=~/.config/steady-video-signing
version=$(sed -n 's/^appVersionName=//p' gradle.properties)
[ "$(gh run view "$1" --json conclusion -q .conclusion)" = success ] || { echo "that run is not green"; exit 1; }
commit=$(gh run view "$1" --json headSha -q .headSha)
folder=$(mktemp -d); trap 'rm -rf "$folder"' EXIT
gh run download "$1" -n app -D "$folder/built"
mkdir "$folder/signed"
python3 -I tools/sign_apk.py "$folder/built/Steady-Video.apk" "$folder/signed/Steady-Video.apk" "$key/key.pem" "$key/cert.pem"
gh release create "v$version" "$folder/signed/Steady-Video.apk" --latest --target "$commit" --title "Steady Video $version" \
  --notes "Open Steady-Video.apk on your phone (Android 10 or newer) and tap Install. Updates go over the old version."
