#!/usr/bin/env bash
# Encrypt the release signing key for Play App Signing with Google's PEPK tool, on the operator's
# trusted machine. Prompts for the base64 keystore, keystore password, key alias and key password.
# The keystore and the passwords reach no command line, the shell history or a file outside a
# private temp dir; the key alias, which is not secret, is passed to keytool and pepk as an argument.
# Usage: play-export-signing-key.sh [--cert-sha256 HEX] [--pepk PATH] [--keystore-base64-file PATH]
#          [--output PATH] <encryption_public_key.pem from Play Console>
# The keystore base64 is read from --keystore-base64-file, else from stdin when it is not a
# terminal, else pasted at the prompt.
set -euo pipefail

# Google's download link in Play Console; unchanged since 2022-08-15.
pepk_url=https://www.gstatic.com/play-apps-publisher-rapid/signing-tool/prod/pepk.jar
pepk_sha256=aaccc0774b240aa5304bdad2a49865e92f229ca73209ecb6eaafe75dc858e24e
# SHA-256 of the release certificate (vars.RELEASE_CERT_SHA256), as in every released APK.
cert_sha256=d93a83921e155393dc13fe6a5f56a04452f04ae107193cc01f88aca39f068e2e
output=avoska-play-signing-key.zip
pepk_jar=
keystore_file=
pem=

die() { echo "error: $*" >&2; exit 1; }
usage() { sed -n '5,6p' "$0" | sed 's/^# //' >&2; exit 2; }

while [ $# -gt 0 ]; do
  case "$1" in
    --cert-sha256) [ $# -ge 2 ] || usage; cert_sha256=$2; shift 2 ;;
    --pepk) [ $# -ge 2 ] || usage; pepk_jar=$2; shift 2 ;;
    --keystore-base64-file) [ $# -ge 2 ] || usage; keystore_file=$2; shift 2 ;;
    --output) [ $# -ge 2 ] || usage; output=$2; shift 2 ;;
    -h|--help) usage ;;
    -*) usage ;;
    *) [ -z "$pem" ] || usage; pem=$1; shift ;;
  esac
done
[ -n "$pem" ] || usage

if [ -n "${CI:-}" ] || [ -n "${GITHUB_ACTIONS:-}" ]; then
  die "this script handles the private release key and runs only on the operator's machine, not in CI"
fi
{ : </dev/tty; } 2>/dev/null || die "needs a terminal for the password prompts"
for tool in java keytool curl base64 od; do
  command -v "$tool" >/dev/null || die "$tool not found"
done
# pepk.jar needs Java 11 or newer (class file version 55). On macOS without a JDK, /usr/bin/java
# and /usr/bin/keytool are stubs that only print an error.
no_jdk="install a JDK 11 or newer (for example Temurin) and put its bin directory on PATH"
java_version="$(java -version 2>&1)" || die "java does not run: $no_jdk"
java_major="$(printf '%s\n' "$java_version" | sed -n 's/.*version "\([0-9][0-9]*\)\.*\([0-9]*\).*/\1 \2/p' | head -n 1)"
case "$java_major" in
  "1 "*) java_major="${java_major#1 }" ;;
  *) java_major="${java_major%% *}" ;;
esac
[[ "$java_major" =~ ^[0-9]+$ ]] || die "cannot read the Java version from java -version: $no_jdk"
[ "$java_major" -ge 11 ] || die "Java $java_major found, pepk.jar needs 11 or newer: $no_jdk"
keytool -help >/dev/null 2>&1 || die "keytool does not run: $no_jdk"
if command -v sha256sum >/dev/null; then
  sha256() { sha256sum | cut -d' ' -f1; }
elif command -v shasum >/dev/null; then
  sha256() { shasum -a 256 | cut -d' ' -f1; }
else
  die "sha256sum or shasum not found"
fi
b64decode() { base64 -d 2>/dev/null || base64 -D; }
normalize_hex() { tr -d ': \n' | tr '[:upper:]' '[:lower:]'; }

cert_sha256="$(printf '%s' "$cert_sha256" | normalize_hex)"
[[ "$cert_sha256" =~ ^[0-9a-f]{64}$ ]] || die "--cert-sha256 is not a SHA-256 hex digest"
[ -f "$pem" ] || die "$pem: no such file"
grep -q -- '-----BEGIN PUBLIC KEY-----' "$pem" || die "$pem: not a PEM public key"
[ ! -e "$output" ] || die "$output already exists"

umask 077
work="$(mktemp -d "${TMPDIR:-/tmp}/avoska-pepk.XXXXXX")"
saved_tty=
cleanup() {
  [ -z "$saved_tty" ] || stty "$saved_tty" </dev/tty 2>/dev/null || true
  rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

# PEPK
if [ -z "$pepk_jar" ]; then
  echo "Downloading $pepk_url"
  curl -fsSL --proto '=https' -o "$work/pepk.jar" "$pepk_url"
  pepk_jar="$work/pepk.jar"
fi
[ -f "$pepk_jar" ] || die "$pepk_jar: no such file"
actual="$(sha256 <"$pepk_jar")"
[ "$actual" = "$pepk_sha256" ] || die "pepk.jar SHA-256 $actual, expected $pepk_sha256"

# Secrets
if [ -n "$keystore_file" ]; then
  keystore_b64="$(cat -- "$keystore_file")"
elif [ ! -t 0 ]; then
  keystore_b64="$(cat)"
else
  # A pasted line can exceed the terminal's line limit (4096 bytes on Linux, 1024 on macOS),
  # so read it in non-canonical mode until an empty line.
  echo "Paste the keystore base64, then press Enter on an empty line:" >/dev/tty
  saved_tty="$(stty -g </dev/tty)"
  stty -echo -icanon min 1 time 0 </dev/tty
  keystore_b64=
  while IFS= read -r line </dev/tty; do
    line="${line//[[:space:]]/}"
    [ -n "$line" ] || break
    keystore_b64+=$line
  done
  stty "$saved_tty" </dev/tty
  saved_tty=
fi
keystore_b64="${keystore_b64//[[:space:]]/}"
[[ "$keystore_b64" =~ ^[A-Za-z0-9+/]+=*$ ]] || die "the keystore input is not base64"
printf '%s' "$keystore_b64" | b64decode >"$work/release.keystore" || die "cannot decode the keystore base64"
unset keystore_b64
echo "Keystore decoded: $(wc -c <"$work/release.keystore" | tr -d ' ') bytes"

read_secret() {
  local value
  IFS= read -r -s -p "$1: " value </dev/tty
  echo >/dev/tty
  printf '%s' "$value"
}
AVOSKA_STORE_PASS="$(read_secret 'Keystore password')"
[ -n "$AVOSKA_STORE_PASS" ] || die "the keystore password is required"
IFS= read -r -p 'Key alias: ' alias </dev/tty
[ -n "$alias" ] || die "the key alias is required"
AVOSKA_KEY_PASS="$(read_secret 'Key password (Enter: same as the keystore password)')"
[ -n "$AVOSKA_KEY_PASS" ] || AVOSKA_KEY_PASS=$AVOSKA_STORE_PASS
export AVOSKA_STORE_PASS AVOSKA_KEY_PASS

# Certificate check
if ! keytool -exportcert -keystore "$work/release.keystore" -alias "$alias" \
    -storepass:env AVOSKA_STORE_PASS >"$work/cert.der" 2>"$work/keytool.log"; then
  # keytool writes its errors to stdout.
  cat "$work/cert.der" "$work/keytool.log" >&2
  die "cannot read the certificate of alias '$alias' (wrong keystore password or alias?)"
fi
actual="$(sha256 <"$work/cert.der")"
echo "Certificate SHA-256: $actual"
[ "$actual" = "$cert_sha256" ] || die "certificate differs from the release certificate $cert_sha256"
echo "Matches the release certificate."

# PEPK reads passwords only from its command line or a console prompt. Copy the key into a JKS
# keystore in the private temp dir under a random password, so only that one reaches its
# command line; the real passwords go to keytool through the environment.
AVOSKA_PEPK_PASS="$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')"
export AVOSKA_PEPK_PASS
if ! keytool -importkeystore -noprompt \
    -srckeystore "$work/release.keystore" -srcstorepass:env AVOSKA_STORE_PASS \
    -srcalias "$alias" -srckeypass:env AVOSKA_KEY_PASS \
    -destkeystore "$work/pepk.jks" -deststoretype JKS -destalias "$alias" \
    -deststorepass:env AVOSKA_PEPK_PASS -destkeypass:env AVOSKA_PEPK_PASS \
    >"$work/keytool.log" 2>&1; then
  cat "$work/keytool.log" >&2
  die "cannot read the private key of alias '$alias' (wrong key password?)"
fi
unlink "$work/release.keystore"
unset AVOSKA_STORE_PASS AVOSKA_KEY_PASS

if ! java -jar "$pepk_jar" --keystore="$work/pepk.jks" --alias="$alias" \
    --output="$work/key.zip" --include-cert --rsa-aes-encryption \
    --encryption-key-path="$pem" \
    --keystore-pass="$AVOSKA_PEPK_PASS" --key-pass="$AVOSKA_PEPK_PASS" \
    </dev/null >"$work/pepk.log" 2>&1; then
  cat "$work/pepk.log" >&2
  die "pepk failed"
fi
[ -s "$work/key.zip" ] || die "pepk wrote no output"
mv -- "$work/key.zip" "$output"

cert_colons="$(printf '%s' "$cert_sha256" | tr '[:lower:]' '[:upper:]' | sed 's/../&:/g; s/:$//')"
cat <<EOF

Wrote $output (encrypted for Google Play; the key can be read only by Google).
Next steps in Play Console, on the release you are creating:
  App signing preferences → Provide a copy of your app signing key.
  Step 4, Upload your encrypted private key: select $output.
  Skip step 5 (a new upload key is optional; the Release workflow signs App Bundles with this
  same key) → Save.
Then check App integrity → Play app signing: the app signing key certificate and the upload key
certificate both show the SHA-256
  $cert_colons
Delete $output once they do.
EOF
