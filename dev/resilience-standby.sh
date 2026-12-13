#!/usr/bin/env bash
# Install the static App Standby overlay in the disposable Resilience CI guest.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/device-wait.sh"
die() { printf '%s\n' "$*" >&2; exit 1; }
sdk="${ANDROID_HOME:?Android SDK is required}"
tools="$sdk/build-tools/37.0.0"
api="$(timeout 15 adb shell getprop ro.build.version.sdk | tr -d '\r')"
[[ "$api" =~ ^[0-9]+$ ]]
out="$(mktemp -d "${RUNNER_TEMP:?Run this helper in CI}/resilience-standby.XXXXXXXX")"
mkdir -p "$out/res/values"
cat >"$out/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="app.avoska.resilience.power">
    <overlay android:targetPackage="android" android:isStatic="true" android:priority="999" />
    <application android:hasCode="false" />
</manifest>
XML
cat >"$out/res/values/power.xml" <<'XML'
<resources>
    <bool name="config_enableAutoPowerModes">true</bool>
</resources>
XML
"$tools/aapt2" compile --dir "$out/res" -o "$out/resources.zip"
"$tools/aapt2" link --min-sdk-version 34 --target-sdk-version 36 --no-resource-deduping --no-resource-removal \
  -I "$sdk/platforms/android-$api/android.jar" --manifest "$out/AndroidManifest.xml" \
  -o "$out/standby.apk" "$out/resources.zip"
# The vendor partition authorizes the overlay. Its APK uses a disposable signing key.
keytool -genkeypair -keystore "$out/standby.jks" -storepass android -alias standby \
  -keyalg RSA -validity 1 -dname 'CN=Resilience CI overlay' -noprompt
"$tools/apksigner" sign --ks "$out/standby.jks" --ks-pass pass:android "$out/standby.apk"

unroot() {
  timeout 20 adb unroot
  timeout 30 adb wait-for-device
}
trap unroot EXIT
timeout 20 adb root
timeout 30 adb wait-for-device
remount="$(timeout 60 adb remount 2>&1)" || die "$remount"
printf '%s\n' "$remount"
if [[ "$remount" == *"Now reboot your device for settings to take effect"* ]]; then
  # The first remount disabled verity and prepared overlayfs. The guest must boot with it.
  OUT="$out"
  old_boot="$(device_read 'cat /proc/sys/kernel/random/boot_id')"
  booted() { #@observer
    local boot completed
    boot="$(device_read 'cat /proc/sys/kernel/random/boot_id')" || return 2
    [[ "$boot" =~ ^[0-9a-f-]{36}$ ]] || return 2
    [ "$boot" != "$old_boot" ] || return 1
    completed="$(device_read 'getprop sys.boot_completed')" || return 2
    [ "$completed" = 1 ]
  }
  timeout 30 adb reboot
  wait_until 240 "the CI guest boots with the writable overlayfs" booted || die "$WAIT_LAST"
  timeout 20 adb root
  timeout 30 adb wait-for-device
  timeout 60 adb remount
fi
timeout 20 adb shell mkdir -p /vendor/overlay
timeout 30 adb push "$out/standby.apk" /vendor/overlay/AvoskaResilienceStandby.apk
timeout 20 adb shell restorecon /vendor/overlay/AvoskaResilienceStandby.apk
