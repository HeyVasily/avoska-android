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
    RELEASE_CERT_SHA256="$(keytool -exportcert -keystore "$keystore" -alias "$RELEASE_KEY_ALIAS" \
      -storepass:env RELEASE_KEYSTORE_PASSWORD | sha256sum | cut -d' ' -f1)"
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
certs="$("$apksigner" verify --verbose --print-certs -Werr "$output/$name")"
printf '%s\n' "$certs"
# Every signature block must carry the expected certificate, and only that one.
expected="$(printf '%s' "${RELEASE_CERT_SHA256:?}" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
actual="$(printf '%s\n' "$certs" | sed -n 's/.*certificate SHA-256 digest: //p' | sort -u)"
if [[ "$actual" != "$expected" ]]; then
  echo "Signing certificate SHA-256 differs from RELEASE_CERT_SHA256" >&2
  exit 1
fi
bash dev/check-16kb.sh "$output/$name"
cd "$output"
sha256sum "$name" > "$name.sha256"
