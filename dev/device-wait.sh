# shellcheck shell=bash
# shellcheck disable=SC2034 # DEVICE_* are read by the scripts that source this file.
# Device reads and waits shared by dev/e2e-emulator.sh, dev/instrumented-tests.sh,
# dev/bundle-smoke.sh and dev/emulator-attempts.sh (docs/verification.md, "Rules for the script").
# Sourced; the caller defines `die` and OUT (the results directory) before it waits.
#
# An observer returns 0 (holds), 1 (does not hold) or 2 or more (unknown). Only a completed read
# may conclude "does not hold" or an absence: a failed, cut or empty read is unknown.

# Bound an operation by the current wait's deadline, with 0 meaning no default limit.
wait_budget() {
  local limit=$1 left
  if ((${WAIT_DEADLINE:-0} > 0)); then
    left=$((WAIT_DEADLINE - $(now_us)))
    ((left > 0)) || return 124
    if ((limit == 0 || left < limit * 1000000)); then
      printf -v limit '%d.%06d' "$((left / 1000000))" "$((left % 1000000))"
    fi
  fi
  printf '%s' "$limit"
}

device_adb() {
  local limit
  limit=$(wait_budget "$1") || { printf 'adb: the wait has run out of time\n' >&2; return 124; }
  shift
  if [ "$limit" = 0 ]; then
    command adb "$@"
  else
    LC_ALL=C timeout --foreground -k 2 "$limit" adb "$@"
  fi
}

# device_sh <command>: DEVICE_OUT and DEVICE_RC hold the device's stdout and remote status.
# DEVICE_RAW preserves line endings for callers that validate lengths.
# A read needs successful adb transport, empty stderr and this call's completion trailer.
# An expected remote stderr result can be redirected to stdout by the device command itself.
DEVICE_OUT=
DEVICE_RAW=
DEVICE_RC=
device_sh() {
  local out nonce trailer sentinel transport=0
  DEVICE_RC=
  DEVICE_RAW=
  nonce="$(od -An -N16 -tx1 /dev/urandom)" || nonce=
  nonce=${nonce//[[:space:]]/}
  if [[ ! "$nonce" =~ ^[0-9a-f]{32}$ ]]; then
    DEVICE_OUT="could not generate a completion trailer"
    return 2
  fi
  trailer="AVOSKA-RC-$nonce="
  # Keep stderr separate while checking it, then include it in the diagnostic on failure.
  out="$(
    exec 3>&1
    rc=0
    err="$(device_adb 20 shell "$1; avoska_rc=\$?; echo; echo ${trailer}\$avoska_rc" 2>&1 >&3)" || rc=$?
    if [ -n "$err" ]; then
      printf '\n%s\n' "$err"
      exit 2
    fi
    exit "$rc"
  )" || transport=$?
  sentinel=$'\n'"${trailer}([0-9]+)"$'\r?$'
  if [ "$transport" = 0 ] && [[ "$out" =~ $sentinel ]]; then
    DEVICE_RC=${BASH_REMATCH[1]}
    DEVICE_RAW=${out%$'\n'"${trailer}"*}
    DEVICE_OUT=${DEVICE_RAW//$'\r'/}
    DEVICE_OUT=${DEVICE_OUT%$'\n'}
    return 0
  fi
  DEVICE_OUT="incomplete read of '$1': ${out:-no output}"
  return 2
}

# device_read <command>: print stdout only after a completed, successful remote command.
device_read() {
  if device_sh "$1" && [ "$DEVICE_RC" = 0 ]; then
    printf '%s' "$DEVICE_OUT"
  else
    printf 'device read (%s) %s: %s\n' "${DEVICE_RC:-unknown}" "$1" "$DEVICE_OUT" >&2
    return 2
  fi
}

# dumpsys can report a Binder error or timeout on stdout with a successful exit status.
device_dump() {
  local dump
  dump="$(device_read "$1")" || return 2
  if [ -z "$dump" ] ||
    grep -qiE '^[[:blank:]]*(Error dumping service|Can.t find service|Permission Denial|Exception occurred|\*\*\* SERVICE .*DUMP TIMEOUT)' <<<"$dump"; then
    printf 'invalid dump: %s\n' "${dump:0:300}" >&2
    return 2
  fi
  printf '%s\n' "$dump"
}

# Quote one argument for Android's shell, including literal apostrophes.
device_quote() { printf "'%s'" "${1//\'/\'\\\'\'}"; }

# app_pids: a list of positive PIDs, or 1 for a completed pidof that found no process.
app_pids() {
  if device_sh "pidof $PKG"; then
    local pids=$DEVICE_OUT
    if [ "$DEVICE_RC" = 1 ] && [ -z "$pids" ]; then return 1; fi
    if [ "$DEVICE_RC" = 0 ] && [[ "$pids" =~ ^[1-9][0-9]*(\ [1-9][0-9]*)*$ ]]; then
      # Syncthing's time_android.go init() runs getprop: its child keeps the app's name until exec.
      if [[ "$pids" == *' '* ]]; then app_roots "$pids"; return; fi
      printf '%s\n' "$pids"
      return 0
    fi
  fi
  printf 'pidof status %s: %s\n' "${DEVICE_RC:-unknown}" "$DEVICE_OUT" >&2
  return 2
}
# app_roots <pids>: those of <pids> that are alive and whose parent is not one of them.
app_roots() {
  local pids=" $1 " line pid ppid rest roots=
  if ! device_sh "for p in $1; do cat /proc/\$p/stat 2>/dev/null; done; true" || [ "$DEVICE_RC" != 0 ]; then
    printf 'process stat status %s: %s\n' "${DEVICE_RC:-unknown}" "$DEVICE_OUT" >&2
    return 2
  fi
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    pid=${line%% *}
    rest=${line##*)}
    read -r _ ppid _ <<<"$rest"
    if [[ ! "$pid" =~ ^[1-9][0-9]*$ || ! "$ppid" =~ ^[0-9]+$ || "$pids" != *" $pid "* ]]; then
      printf 'unexpected process stat: %s\n' "${line:0:200}" >&2
      return 2
    fi
    [[ "$pids" == *" $ppid "* ]] || roots+="${roots:+ }$pid"
  done <<<"$DEVICE_OUT"
  [ -n "$roots" ] || return 1
  printf '%s\n' "$roots"
}
app_pid() {
  local pid
  pid="$(app_pids)" || return
  if [[ "$pid" == *' '* ]]; then
    printf 'expected one app process, got %s\n' "$pid" >&2
    return 2
  fi
  printf '%s\n' "$pid"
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
# reached it, however it was called. Nested waits leave the enclosing poll's mark intact.
log_source() { printf 'read\n' >"$OUT/log-source.mark"; }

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
  local limit=$1 what=$2 start now rc=2 polls=0 unknown=0 result=timeout
  local WAIT_DEADLINE=${WAIT_DEADLINE:-0} WAIT_DEPTH=$((${WAIT_DEPTH:-0} + 1))
  shift 2
  start=$(now_us)
  now=$start
  local deadline=$((start + limit * WAIT_SCALE_US)) output="$OUT/wait-last.txt"
  if ((WAIT_DEADLINE == 0 || deadline < WAIT_DEADLINE)); then WAIT_DEADLINE=$deadline; fi
  if ((WAIT_DEPTH > 1)); then output="$OUT/wait-last-$WAIT_DEPTH.txt"; fi
  while ((now < WAIT_DEADLINE)); do
    if ((WAIT_DEPTH == 1)); then : >"$OUT/log-source.mark"; fi
    now=$(now_us)
    ((now < WAIT_DEADLINE)) || break
    polls=$((polls + 1))
    rc=0
    "$@" >"$output" 2>&1 || rc=$?
    if ((WAIT_DEPTH == 1)) && [ -s "$OUT/log-source.mark" ]; then
      die "the wait for \"$what\" read a log through $*: waits observe state, logs are read after the fact"
    fi
    now=$(now_us)
    if [ "$rc" = 0 ] && ((now < WAIT_DEADLINE)); then
      result=ok
      break
    fi
    [ "$rc" = 1 ] || unknown=$((unknown + 1))
    ((now < WAIT_DEADLINE)) || break
    sleep 1
    now=$(now_us)
  done
  if [ "$rc" = 0 ]; then WAIT_LAST=true; elif [ "$rc" = 1 ]; then WAIT_LAST=false; else WAIT_LAST="unknown (status $rc)"; fi
  if ((polls > 0)) && [ -s "$output" ]; then WAIT_LAST+=": $(tail -c 300 "$output" | tr '\n' ' ')"; fi
  if [ -n "${WAITS:-}" ]; then
    printf '{"what":%s,"limit_s":%s,"scaled_limit_s":%d.%03d,"elapsed_s":%d.%03d,"polls":%d,"unknown":%d,"result":"%s"}\n' \
      "$(json_string "$what")" "$limit" $((limit * WAIT_SCALE_US / 1000000)) $((limit * WAIT_SCALE_US / 1000 % 1000)) \
      $(((now - start) / 1000000)) $(((now - start) / 1000 % 1000)) "$polls" "$unknown" "$result" >>"$WAITS"
  fi
  [ "$result" = ok ] && return 0
  printf 'timed out after %ss: %s; last observation: %s\n' "$limit" "$what" "$WAIT_LAST" >&2
  return 1
}
