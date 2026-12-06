#!/usr/bin/env bash
# Emulator boot diagnostics and the verdict of the emulator jobs in .github/workflows/emulator.yml
# (docs/ci.md, "Emulator boot failures"). Each attempt runs the emulator with its own log
# directory; the job's script writes "booted" there first, so a missing marker means the emulator
# did not boot.
#
# Usage: bash dev/emulator-attempts.sh ready-16kb
#          waits for the boot broadcasts and guest memory pressure to settle
#        bash dev/emulator-attempts.sh diagnose ATTEMPT_DIR OUT_DIR
#          writes booted=true or booted=false to GITHUB_OUTPUT; when the emulator did not boot,
#          saves its logs and the runner's KVM, memory, disk and process state in OUT_DIR, then
#          stops what is left of the emulator so the next attempt starts clean
#        bash dev/emulator-attempts.sh verdict NAME
#          fails unless the first attempt passed, or the first did not boot and the second passed;
#          reads FIRST, FIRST_BOOTED, SECOND and SECOND_BOOTED (step outcomes and outputs)
set -uo pipefail

ready_16kb() {
  local page
  page="$(timeout 10 adb shell getconf PAGE_SIZE | tr -d '\r')" || return 1
  if [ "$page" != 16384 ]; then
    printf '::error::Expected 16384-byte pages, found %s\n' "$page" >&2
    return 1
  fi

  # sys.boot_completed can precede delivery of BOOT_COMPLETED to user 0.
  timeout 120 adb logcat -b main -b system -s ActivityManager:I \
    -e 'Finished processing BOOT_COMPLETED for u0$' -m 1 || {
    printf '::error::Could not confirm delivery of BOOT_COMPLETED to user 0\n' >&2
    return 1
  }
  timeout 60 adb shell am wait-for-broadcast-idle || {
    printf '::error::Could not confirm that the broadcast queues are idle\n' >&2
    return 1
  }

  local deadline=$((SECONDS + 120)) stable_since=$SECONDS previous='' kills='' available=''
  while [ "$SECONDS" -lt "$deadline" ]; do
    kills="$(timeout 10 adb logcat -d -b main -b system -s lowmemorykiller lmkd |
      awk '/: Kill / { last = $0 } END { print last }')" || return 1
    available="$(timeout 10 adb shell cat /proc/meminfo |
      awk '$1 == "MemAvailable:" { print $2 }')" || return 1
    if [ "$kills" != "$previous" ] || [ "${available:-0}" -lt 524288 ]; then
      stable_since=$SECONDS
    elif [ "$((SECONDS - stable_since))" -ge 10 ]; then
      printf '16 KB emulator ready: %s KiB available, no lmkd kills for 10s\n' "$available"
      return 0
    fi
    previous=$kills
    sleep 1
  done
  printf '::error::Guest memory pressure persisted: %s KiB available. Last lmkd kill: %s\n' \
    "$available" "$kills" >&2
  return 1
}

diagnose() {
  local attempt=$1 out=$2
  if [ -e "$attempt/booted" ]; then
    printf 'booted=true\n' >>"${GITHUB_OUTPUT:-/dev/null}"
    return 0
  fi
  printf 'booted=false\n' >>"${GITHUB_OUTPUT:-/dev/null}"
  mkdir -p "$out"
  cp -- "$attempt"/emulator.log "$attempt"/boot-logcat.txt "$out/" 2>/dev/null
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

case "${1:-}" in
  ready-16kb) ready_16kb ;;
  diagnose) diagnose "${2:?attempt directory}" "${3:?output directory}" ;;
  verdict) verdict "${2:?job name}" ;;
  *) printf 'usage: emulator-attempts.sh ready-16kb | diagnose ATTEMPT_DIR OUT_DIR | verdict NAME\n' >&2; exit 2 ;;
esac
