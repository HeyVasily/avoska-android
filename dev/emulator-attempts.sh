#!/usr/bin/env bash
# Emulator boot diagnostics and the verdict of the emulator jobs in .github/workflows/emulator.yml
# (docs/ci.md, "Emulator boot failures"). Each attempt runs the emulator with its own log
# directory; the job's script writes "booted" there first, so a missing marker means the emulator
# did not boot.
#
# Usage: bash dev/emulator-attempts.sh ready-16kb ATTEMPT_DIR
#          waits until the device reports BOOT_COMPLETED received (ro.runtime.firstboot, read as
#          root) and guest memory pressure settles; ATTEMPT_DIR/boot-logcat.txt stays a diagnostic
#        bash dev/emulator-attempts.sh expect-display WIDTHxHEIGHT DPI
#          fails unless the emulator booted with this display
#        bash dev/emulator-attempts.sh capture-adb-transport LOG_FILE
#          records a read-only host and guest ADB snapshot
#        bash dev/emulator-attempts.sh diagnose ATTEMPT_DIR OUT_DIR
#          writes booted=true or booted=false to GITHUB_OUTPUT and saves the attempt logs in
#          OUT_DIR. For a boot failure, also saves runner diagnostics and stops the emulator.
#        bash dev/emulator-attempts.sh verdict NAME
#          fails unless the first attempt passed, or the first did not boot and the second passed;
#          reads FIRST, FIRST_BOOTED, SECOND and SECOND_BOOTED (step outcomes and outputs)
set -uo pipefail
# device_sh (dev/device-wait.sh): a device read counts only with its completion sentinel.
# shellcheck source=dev/device-wait.sh
source "$(dirname "${BASH_SOURCE[0]}")/device-wait.sh"

available_memory() {
  timeout 10 adb shell cat /proc/meminfo | awk '
    { sub(/\r$/, "") }
    $1 == "MemAvailable:" {
      fields++
      if (NF == 3 && $2 ~ /^[0-9]+$/ && length($2) <= 9 && $3 == "kB") available = $2
    }
    END { if (fields != 1 || available == "") exit 1; print available }
  '
}

# lmk_kills: Android's count of low memory kills since boot (`dumpsys activity lmk`). Fails unless
# the read completed (device_sh) and every line is one the dump prints: its header, one
# "Total number of kills: N" and the per-level counts. A diagnostic on stderr fails it too.
lmk_kills() {
  device_sh "dumpsys activity lmk" && [ "$DEVICE_RC" = 0 ] || return 1
  awk '
    NR == 1 { if ($0 != "ACTIVITY MANAGER LMK KILLS (dumpsys activity lmk)") exit 1; next }
    /^  Total number of kills: [0-9]+$/ { total++; n = $NF; next }
    /^    kills at or below oom_adj -?[0-9]+: [0-9]+$/ { next }
    { exit 1 }
    END { if (total != 1) exit 1; print n }
  ' <<<"$DEVICE_OUT"
}

# root_shell: 0 when `su 0` gives a root shell, 1 when a completed read shows it does not, 2 when
# the read did not complete.
root_shell() {
  device_sh "su 0 id -u 2>&1" || return 2
  [ "$DEVICE_RC" = 0 ] && [ "$DEVICE_OUT" = 0 ]
}

# boot_received: user 0 is unlocked and Android's BootReceiver has received BOOT_COMPLETED: it sets
# ro.runtime.firstboot (readable as root) when it does. sys.boot_completed can precede that.
boot_received() {
  device_sh "su 0 getprop ro.runtime.firstboot" && [ "$DEVICE_RC" = 0 ] &&
    [[ "$DEVICE_OUT" =~ ^[1-9][0-9]*$ ]] || return 1
  device_sh "dumpsys activity users" && [ "$DEVICE_RC" = 0 ] &&
    grep -q 'User #0: state=RUNNING_UNLOCKED' <<<"$DEVICE_OUT"
}

readiness_seconds() { printf '%s\n' "$SECONDS"; }

ready_16kb() {
  local page='' rc deadline=$(( $(readiness_seconds) + 120 ))
  while :; do
    rc=0
    root_shell || rc=$?
    [ "$rc" != 0 ] || break
    if [ "$rc" = 1 ]; then
      printf '::error::The readiness gate needs a root shell (su 0, userdebug image): %s\n' "$DEVICE_OUT" >&2
      return 1
    fi
    if [ "$(readiness_seconds)" -ge "$deadline" ]; then
      printf '::error::Could not read whether su 0 gives a root shell: %s\n' "$DEVICE_OUT" >&2
      return 1
    fi
    sleep 1
  done
  until boot_received; do
    if [ "$(readiness_seconds)" -ge "$deadline" ]; then
      printf '::error::The device did not report BOOT_COMPLETED received by unlocked user 0 (ro.runtime.firstboot)\n' >&2
      return 1
    fi
    sleep 1
  done
  until page="$(timeout 10 adb shell getconf PAGE_SIZE | tr -d '\r')" && [[ "$page" =~ ^[0-9]+$ ]]; do
    if [ "$(readiness_seconds)" -ge "$deadline" ]; then
      printf '::error::Could not read the guest page size\n' >&2
      return 1
    fi
    sleep 1
  done
  if [ "$page" != 16384 ]; then
    printf '::error::Expected 16384-byte pages, found %s\n' "$page" >&2
    return 1
  fi
  until timeout 60 adb shell am wait-for-broadcast-idle; do
    if [ "$(readiness_seconds)" -ge "$deadline" ]; then
      printf '::error::Could not confirm that the broadcast queues are idle\n' >&2
      return 1
    fi
    sleep 1
  done

  local stable_since=0 samples=0 previous='' kills='' available='' sampled_at
  deadline=$(( $(readiness_seconds) + 120 ))
  while [ "$(readiness_seconds)" -lt "$deadline" ]; do
    if available="$(available_memory)" && [ "$available" -ge 524288 ] &&
       kills="$(lmk_kills)"; then
      sampled_at="$(readiness_seconds)"
      if [ "$samples" -eq 0 ] || [ "$kills" != "$previous" ]; then
        stable_since=$sampled_at
        samples=1
      else
        samples=$((samples + 1))
      fi
      previous=$kills
      if [ "$samples" -ge 3 ] && [ "$((sampled_at - stable_since))" -ge 10 ]; then
        # Read the kills again immediately before accepting the quiet window.
        if kills="$(lmk_kills)" &&
           [ "$kills" = "$previous" ] && [ "$(readiness_seconds)" -lt "$deadline" ]; then
          printf '16 KB emulator ready: %s KiB available, no lmkd kills for 10s\n' "$available"
          return 0
        fi
        samples=0
      fi
    else
      samples=0
    fi
    sleep 1
  done
  printf '::error::Guest memory did not settle. Available KiB: %s. Low memory kills: %s\n' \
    "${available:-unknown}" "${kills:-unknown}" >&2
  return 1
}

expect_page_size() {
  local expected=$1 page
  page="$(adb shell getconf PAGE_SIZE | tr -d '\r')" || return 1
  if [ "$page" != "$expected" ]; then
    printf '::error::Expected %s-byte pages, found %s\n' "$expected" "$page" >&2
    return 1
  fi
}

# expect_display <width>x<height> <dpi>: the emulator booted with this display and nothing overrides it.
expect_display() {
  local display
  display="$(device_read "wm size && wm density")" || return 1
  if [ "$display" != "Physical size: $1"$'\n'"Physical density: $2" ]; then
    printf '::error::Expected a %s display at %s dpi, found %s\n' "$1" "$2" "${display//$'\n'/, }" >&2
    return 1
  fi
}

capture_adb_transport() {
  local log=$1 sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}} config
  if ! mkdir -p -- "$(dirname -- "$log")"; then
    printf '::warning::Could not create the ADB transport diagnostics directory\n' >&2
    return 0
  fi
  {
    date -u '+%Y-%m-%d %H:%M:%S.%N UTC'
    echo '== Host VirtioVsockPipe settings'
    for config in "$sdk/emulator/lib/advancedFeatures.ini" \
        "$sdk/system-images/android-36/${AVOSKA_ADB_TRANSPORT_IMAGE:-}/x86_64/advancedFeatures.ini"; do
      printf '%s\n' "$config"
      if [ -r "$config" ]; then
        grep -E '^[[:space:]]*VirtioVsockPipe[[:space:]]*=' "$config" || echo 'No explicit setting'
      else
        echo 'File unavailable'
      fi
    done
    echo '== Host ADB device and path'
    timeout 5 adb devices -l
    timeout 5 adb get-devpath
    echo '== Host TCP sockets on emulator ADB port'
    ss -tnp 'sport = :5555 or dport = :5555'
    echo '== Guest ADB properties and sockets'
    timeout 15 adb shell '
      for prop in ro.build.fingerprint ro.build.type ro.kernel.qemu ro.boot.qemu ro.boot.qemu.virtiowifi \
          ro.adb.secure service.adb.listen_addrs service.adb.tcp.port persist.adb.tcp.port \
          persist.adb.tls_server.enable ro.adb.qemud service.adb.transport init.svc.adbd \
          sys.usb.config sys.usb.state; do
        printf "%s=%s\n" "$prop" "$(getprop "$prop")"
      done
    '
    for config in /proc/net/tcp /proc/net/tcp6; do
      printf '== Guest %s port 5555 (15B3): state and inode\n' "$config"
      timeout 5 adb shell cat "$config" | awk '
        $2 ~ /:15B3$/ { printf "state=%s inode=%s\n", $4, $10 }
      '
    done
    echo '== Guest vsock (ss)'
    timeout 5 adb shell ss -a -n -f vsock
  } >"$log" 2>&1 || true
}

diagnose() {
  local attempt=$1 out=$2 booted=false
  if [ -e "$attempt/booted" ]; then
    booted=true
  fi
  printf 'booted=%s\n' "$booted" >>"${GITHUB_OUTPUT:-/dev/null}"
  mkdir -p "$out"
  cp -- "$attempt"/emulator.log "$attempt"/boot-logcat.txt "$out/" 2>/dev/null
  if [ "$booted" = true ]; then
    return 0
  fi
  {
    echo "== date"; date -u
    echo "== uptime"; uptime
    echo "== /dev/kvm"; ls -l /dev/kvm
    echo "== user"; id
    echo "== kvm modules"; lsmod | grep -E '^kvm'
    echo "== CPU virtualisation flags"; grep -cE 'vmx|svm' /proc/cpuinfo
    echo "== CPUs"; nproc
    echo "== memory"; free -m
    echo "== disk"; df -h
    echo "== emulator processes"; ps -eo pid,etime,pcpu,pmem,rss,args | grep -E 'qemu|emulator' | grep -v grep
    echo "== AVDs"; ls -la "${ANDROID_AVD_HOME:-$HOME/.android/avd}"
    echo "== emulator version"; "$ANDROID_HOME/emulator/emulator" -version
    echo "== kernel log"; sudo -n dmesg -T | tail -n 300
  } >"$out/runner.txt" 2>&1
  {
    echo "== adb devices"; timeout 20 adb devices -l
    echo "== boot properties"; timeout 20 adb shell getprop
  } >"$out/adb.txt" 2>&1
  timeout 60 adb logcat -d >"$out/logcat.txt" 2>&1
  for f in "${ANDROID_AVD_HOME:-$HOME/.android/avd}"/*.avd/config.ini; do
    [ -f "$f" ] && cp -- "$f" "$out/avd-config.ini"
  done
  # Whatever is left of this emulator would hold the port and KVM for the next attempt.
  timeout 20 adb emu kill >/dev/null 2>&1
  pkill -f qemu-system >/dev/null 2>&1
  local i
  for ((i = 0; i < 30; i++)); do
    pgrep -f qemu-system >/dev/null || break
    sleep 1
  done
  pkill -9 -f qemu-system >/dev/null 2>&1
  timeout 20 adb kill-server >/dev/null 2>&1
  printf '::warning::The emulator did not boot; diagnostics in %s\n' "$out"
  return 0
}

verdict() {
  local name=$1
  if [ "${FIRST:-}" = success ]; then
    return 0
  fi
  if [ "${FIRST_BOOTED:-}" != false ]; then
    printf '::error::%s failed\n' "$name"
    return 1
  fi
  printf '::warning::%s: the emulator did not boot on the first attempt, so the job ran it once more. Find the cause in the emulator-boot diagnostics.\n' "$name"
  if [ "${SECOND:-}" = success ]; then
    return 0
  fi
  if [ "${SECOND_BOOTED:-}" = false ]; then
    printf '::error::%s: the emulator did not boot on the second attempt either\n' "$name"
  else
    printf '::error::%s failed on the second attempt\n' "$name"
  fi
  return 1
}

if [[ "${BASH_SOURCE[0]}" != "$0" ]]; then
  return
fi

case "${1:-}" in
  ready-16kb) ready_16kb "${2:?attempt directory}" ;;
  expect-page-size) expect_page_size "${2:?expected page size in bytes}" ;;
  expect-display) expect_display "${2:?width x height in pixels}" "${3:?density in dpi}" ;;
  capture-adb-transport) capture_adb_transport "${2:?log file}" ;;
  diagnose) diagnose "${2:?attempt directory}" "${3:?output directory}" ;;
  verdict) verdict "${2:?job name}" ;;
  *) printf 'usage: emulator-attempts.sh ready-16kb ATTEMPT_DIR | expect-page-size BYTES | expect-display WIDTHxHEIGHT DPI | capture-adb-transport LOG_FILE | diagnose ATTEMPT_DIR OUT_DIR | verdict NAME\n' >&2; exit 2 ;;
esac
