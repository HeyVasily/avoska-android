# shellcheck shell=bash
# shellcheck disable=SC2034 # DEVICE_OUT and DEVICE_RC are read by the scripts that source this file.
# Device reads and waits shared by dev/e2e-emulator.sh, dev/instrumented-tests.sh,
# dev/bundle-smoke.sh and dev/emulator-attempts.sh (docs/verification.md, "Rules for the script").
# Sourced; the caller defines `die` and OUT (the results directory) before it waits.
#
# An observer returns 0 (holds), 1 (does not hold) or 2 or more (unknown). Only a completed read
# may conclude "does not hold" or an absence: a failed, cut or empty read is unknown.

# device_sh <command>: runs the command in the device shell with a trailing sentinel that carries
# its exit status. DEVICE_OUT holds its output (stdout and stderr), DEVICE_RC its status. Returns 2,
# with DEVICE_OUT holding what came back, when the sentinel is missing: the read did not complete.
# The adb call gets the time left in the current wait (WAIT_DEADLINE), else 20 s.
DEVICE_OUT=
DEVICE_RC=
device_sh() {
  local left=20 out sentinel
  if [ -n "${WAIT_DEADLINE:-}" ]; then
    left=$((WAIT_DEADLINE - SECONDS))
  fi
  DEVICE_RC=
  if [ "$left" -le 0 ]; then
    DEVICE_OUT="not started, the wait has run out of time: $1"
    return 2
  fi
  # The sentinel goes on a line of its own, also after output without a final newline.
  out="$(timeout -k 2 "$left" adb shell "$1; avoska_rc=\$?; echo; echo AVOSKA-RC=\$avoska_rc" 2>&1)" || true
  out=${out//$'\r'/}
  sentinel=$'\n''AVOSKA-RC=([0-9]+)$'
  if [[ "$out" =~ $sentinel ]]; then
    DEVICE_RC=${BASH_REMATCH[1]}
    DEVICE_OUT=${out%$'\n'AVOSKA-RC=*}
    DEVICE_OUT=${DEVICE_OUT%$'\n'}
    return 0
  fi
  DEVICE_OUT="incomplete read of '$1': ${out:-no output}"
  return 2
}

# not <observer...>: the observer's answer negated; unknown stays unknown.
not() { #@observer
  local rc=0
  "$@" || rc=$?
  case $rc in
    0) return 1 ;;
    1) return 0 ;;
    *) return "$rc" ;;
  esac
}

# log_source: the first command of every function that reads logs (#@after, #@diagnostics). It
# writes $OUT/log-source.mark, also from a subshell; wait_until fails the run when an observer
# reached it, however it was called.
log_source() { : >"$OUT/log-source.mark"; }

now_us() { local t=$EPOCHREALTIME; printf '%s' "${t//[!0-9]/}"; }
json_string() {
  local s=${1//\\/\\\\}
  s=${s//\"/\\\"}
  printf '"%s"' "${s//$'\t'/ }"
}

# wait_until <seconds> <description> <observer...>: asks the observer once a second until it holds
# or the timeout (seconds times WAIT_SCALE_US / 10^6) has passed; returns 1 on timeout. The observer
# runs in this shell, so variables it sets stay set. No poll starts after the deadline, so
# WAIT_LAST holds the last attempted observation. Every adb call inside gets the time left
# (WAIT_DEADLINE). With WAITS set, each wait appends its elapsed time there.
WAIT_LAST=
WAIT_SCALE_US=${WAIT_SCALE_US:-1000000}
wait_until() { #@wait
  local limit=$1 what=$2 start deadline now rc polls=0 unknown=0 result=timeout WAIT_DEADLINE
  shift 2
  start=$(now_us)
  deadline=$((start + limit * WAIT_SCALE_US))
  WAIT_DEADLINE=$((SECONDS + (limit * WAIT_SCALE_US + 999999) / 1000000))
  while :; do
    polls=$((polls + 1))
    rm -f "$OUT/log-source.mark"
    rc=0
    "$@" >"$OUT/wait-last.txt" 2>&1 || rc=$?
    [ ! -e "$OUT/log-source.mark" ] ||
      die "the wait for \"$what\" read a log through $*: waits observe state, logs are read after the fact"
    now=$(now_us)
    if [ "$rc" = 0 ]; then
      result=ok
      break
    fi
    [ "$rc" = 1 ] || unknown=$((unknown + 1))
    ((now < deadline)) || break
    sleep 1
    now=$(now_us)
    ((now < deadline)) || break
  done
  if [ "$rc" = 0 ]; then WAIT_LAST=true; elif [ "$rc" = 1 ]; then WAIT_LAST=false; else WAIT_LAST="unknown (status $rc)"; fi
  if [ -s "$OUT/wait-last.txt" ]; then WAIT_LAST+=": $(tail -c 300 "$OUT/wait-last.txt" | tr '\n' ' ')"; fi
  if [ -n "${WAITS:-}" ]; then
    printf '{"what":%s,"limit_s":%s,"scaled_limit_s":%d.%03d,"elapsed_s":%d.%03d,"polls":%d,"unknown":%d,"result":"%s"}\n' \
      "$(json_string "$what")" "$limit" $((limit * WAIT_SCALE_US / 1000000)) $((limit * WAIT_SCALE_US / 1000 % 1000)) \
      $(((now - start) / 1000000)) $(((now - start) / 1000 % 1000)) "$polls" "$unknown" "$result" >>"$WAITS"
  fi
  [ "$result" = ok ] && return 0
  printf 'timed out after %ss: %s; last observation: %s\n' "$limit" "$what" "$WAIT_LAST" >&2
  return 1
}
