#!/usr/bin/env bash
# Sign the checked, already aligned APK. The output directory holds only release assets.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
mode=$1
input=$2
output=$3
tag="$(bash dev/release-version.sh)"
apksigner="$ANDROID_HOME/build-tools/37.0.0/apksigner"
umask 077
keystore="$(mktemp "$RUNNER_TEMP/avoska-signing.XXXXXX")"
trap 'unlink "$keystore"' EXIT

case "$mode" in
  dry-run)
    RELEASE_KEYSTORE_PASSWORD="$(openssl rand -hex 24)"
    export RELEASE_KEYSTORE_PASSWORD
    export RELEASE_KEY_PASSWORD="$RELEASE_KEYSTORE_PASSWORD"
    RELEASE_KEY_ALIAS=avoska-dry-run
    # keytool requires a new path when generating a keystore.
    unlink "$keystore"
    keytool -genkeypair -storetype JKS -keystore "$keystore" -alias "$RELEASE_KEY_ALIAS" \
      -storepass:env RELEASE_KEYSTORE_PASSWORD -keypass:env RELEASE_KEY_PASSWORD \
      -keyalg RSA -keysize 4096 -validity 1 -dname 'CN=Avoska CI Dry Run'
    ;;
  release)
    printf '%s' "${RELEASE_KEYSTORE_BASE64:?}" | base64 --decode > "$keystore"
    unset RELEASE_KEYSTORE_BASE64
    ;;
  *) exit 2 ;;
esac

mkdir -p "$output"
name="avoska-$tag.apk"
"$apksigner" sign --v4-signing-enabled false --ks "$keystore" --ks-key-alias "${RELEASE_KEY_ALIAS:?}" \
  --ks-pass env:RELEASE_KEYSTORE_PASSWORD --key-pass env:RELEASE_KEY_PASSWORD \
  --out "$output/$name" "$input"
unset RELEASE_KEYSTORE_PASSWORD RELEASE_KEY_PASSWORD
"$apksigner" verify --verbose --print-certs -Werr "$output/$name"
bash dev/check-16kb.sh "$output/$name"
cd "$output"
sha256sum "$name" > "$name.sha256"
