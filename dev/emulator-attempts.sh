#!/usr/bin/env bash
# Emulator boot diagnostics and the verdict of the emulator jobs in .github/workflows/emulator.yml
# (docs/ci.md, "Emulator boot failures"). Each attempt runs the emulator with its own log
# directory; the job's script writes "booted" there first, so a missing marker means the emulator
# did not boot.
#
# Usage: bash dev/emulator-attempts.sh ready-16kb ATTEMPT_DIR
#          waits for the boot broadcasts and guest memory pressure to settle, from the state the
#          device reports; ATTEMPT_DIR/boot-logcat.txt stays a diagnostic
#        bash dev/emulator-attempts.sh diagnose ATTEMPT_DIR OUT_DIR
#          writes booted=true or booted=false to GITHUB_OUTPUT and saves the attempt logs in
#          OUT_DIR. For a boot failure, also saves runner diagnostics and stops the emulator.
#        bash dev/emulator-attempts.sh verdict NAME
#          fails unless the first attempt passed, or the first did not boot and the second passed;
#          reads FIRST, FIRST_BOOTED, SECOND and SECOND_BOOTED (step outcomes and outputs)
set -uo pipefail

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

# lmk_kills: the guest's record of low memory kills (`dumpsys activity exit-info`, reason 3), one
# "timestamp pid" line each; a new kill changes it. Fails on a dump that is not complete: no
# header, a dumpsys diagnostic such as a dump timeout (dumpsys may still exit 0), or a record
# whose timestamp line is not followed by its process line.
lmk_kills() {
  local out
  out="$(timeout 20 adb shell dumpsys activity exit-info)" || return 1
  awk '
    { sub(/\r$/, "") }
    NR == 1 { if ($0 !~ /^ACTIVITY MANAGER PROCESS EXIT INFO/) exit 1; next }
    /DUMP TIMEOUT|EXPIRED|Error dumping|Can.t find service/ { exit 1 }
    stamp != "" { if ($0 !~ /^ *process=.* reason=[0-9]+ /) exit 1; if ($0 ~ / reason=3 /) print stamp; stamp = ""; next }
    /^ *timestamp=/ { match($0, /timestamp=[^ ]+ [^ ]+ pid=[0-9]+/); stamp = substr($0, RSTART, RLENGTH); if (stamp == "") exit 1 }
    END { if (NR == 0 || stamp != "") exit 1 }
  ' <<<"$out" | sort
}

# boot_delivered: user 0 is unlocked and the system has finished delivering BOOT_COMPLETED to it:
# the broadcast history holds the system's BOOT_COMPLETED record for user 0 (no target package).
# sys.boot_completed can precede that broadcast by a minute on these images.
boot_delivered() {
  local out
  [ "$(timeout 10 adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || return 1
  out="$(timeout 20 adb shell dumpsys activity users)" || return 1
  grep -Eq 'User #0: state=RUNNING_UNLOCKED' <<<"$out" || return 1
  out="$(timeout 30 adb shell dumpsys activity broadcasts)" || return 1
  awk '
    { sub(/\r$/, "") }
    /^ *Historical Broadcast( modern)? #[0-9]+:$/ { history = NR; next }
    NR == history + 1 && /^ *BroadcastRecord\{[0-9a-f]+ android\.intent\.action\.BOOT_COMPLETED\/u0\} to user 0$/ { record = NR; next }
    NR == record + 1 && /^ *Intent \{ act=android\.intent\.action\.BOOT_COMPLETED / && !/ (pkg|cmp)=/ { found = 1 }
    END { exit !found }
  ' <<<"$out"
}

readiness_seconds() { printf '%s\n' "$SECONDS"; }

ready_16kb() {
  local page='' deadline=$(( $(readiness_seconds) + 120 ))
  until boot_delivered; do
    if [ "$(readiness_seconds)" -ge "$deadline" ]; then
      printf '::error::The device did not report BOOT_COMPLETED delivered to unlocked user 0\n' >&2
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
    "${available:-unknown}" "$(lmk_kills | grep -c . || true)" >&2
  return 1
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
  diagnose) diagnose "${2:?attempt directory}" "${3:?output directory}" ;;
  verdict) verdict "${2:?job name}" ;;
  *) printf 'usage: emulator-attempts.sh ready-16kb ATTEMPT_DIR | diagnose ATTEMPT_DIR OUT_DIR | verdict NAME\n' >&2; exit 2 ;;
esac
