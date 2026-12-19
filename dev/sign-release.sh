#!/usr/bin/env bash
# Sign the checked, already aligned APK with apksigner and the checked App Bundle with jarsigner,
# both with the same key. The output directory holds only release assets.
# Usage: sign-release.sh dry-run|release <unsigned apk> <unsigned aab> <output directory>
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
mode=$1
apk_input=$2
aab_input=$3
output=$4
tag="$(bash dev/release-version.sh)"
apksigner="$ANDROID_HOME/build-tools/37.0.0/apksigner"
umask 077
keystore="$(mktemp "$RUNNER_TEMP/avoska-signing.XXXXXX")"
truststore="$keystore.trust"
trap 'unlink "$keystore"; [ ! -e "$truststore" ] || unlink "$truststore"' EXIT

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
apk="avoska-$tag.apk"
aab="avoska-$tag.aab"
# Keep the entries as the build wrote them, so F-Droid can copy this signature onto its own build
# of the same source (apksigner 35 and later re-pad aligned entries by default).
"$apksigner" sign --alignment-preserved true --v4-signing-enabled false \
  --ks "$keystore" --ks-key-alias "${RELEASE_KEY_ALIAS:?}" \
  --ks-pass env:RELEASE_KEYSTORE_PASSWORD --key-pass env:RELEASE_KEY_PASSWORD \
  --out "$output/$apk" "$apk_input"
# An App Bundle carries a JAR signature; Play reads the upload key from it.
cp -- "$aab_input" "$output/$aab"
jarsigner -keystore "$keystore" -storepass:env RELEASE_KEYSTORE_PASSWORD \
  -keypass:env RELEASE_KEY_PASSWORD -sigalg SHA256withRSA -digestalg SHA-256 \
  "$output/$aab" "$RELEASE_KEY_ALIAS"
unset RELEASE_KEYSTORE_PASSWORD RELEASE_KEY_PASSWORD

expected="$(printf '%s' "${RELEASE_CERT_SHA256:?}" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
# check_cert <file> <SHA-256 of each signing certificate, one per line>: every signature carries
# the expected certificate, and only that one.
check_cert() {
  local actual
  actual="$(printf '%s\n' "$2" | sort -u)"
  if [[ -z "$expected" || "$actual" != "$expected" ]]; then
    echo "$1: signing certificate SHA-256 differs from RELEASE_CERT_SHA256" >&2
    exit 1
  fi
}
certs="$("$apksigner" verify --verbose --print-certs -Werr "$output/$apk")"
printf '%s\n' "$certs"
check_cert "$apk" "$(printf '%s\n' "$certs" | sed -n 's/.*certificate SHA-256 digest: //p')"
certs="$(keytool -printcert -jarfile "$output/$aab")"
printf '%s\n' "$certs"
fingerprints() { sed -n 's/^[[:space:]]*SHA256: //p' | tr -d ':' | tr '[:upper:]' '[:lower:]'; }
check_cert "$aab" "$(printf '%s\n' "$certs" | fingerprints)"
# jarsigner -strict also fails on a self-signed certificate it does not trust, so it trusts only the
# expected certificate. It then fails on an unsigned or changed entry, a signer other than that
# certificate, or a bad certificate.
TRUSTSTORE_PASSWORD="$(openssl rand -hex 24)"
export TRUSTSTORE_PASSWORD
pem="$(keytool -printcert -rfc -jarfile "$output/$aab")"
sed -n '/^-----BEGIN CERTIFICATE-----$/,/^-----END CERTIFICATE-----$/{p;/^-----END/q}' <<< "$pem" |
  keytool -importcert -noprompt -storetype PKCS12 -keystore "$truststore" \
    -storepass:env TRUSTSTORE_PASSWORD -alias release
check_cert "$truststore" "$(keytool -list -v -keystore "$truststore" -storepass:env TRUSTSTORE_PASSWORD | fingerprints)"
jarsigner -verify -strict -keystore "$truststore" -storepass:env TRUSTSTORE_PASSWORD "$output/$aab"
bash dev/check-16kb.sh "$output/$apk"
cd "$output"
sha256sum "$apk" > "$apk.sha256"
sha256sum "$aab" > "$aab.sha256"
