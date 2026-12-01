#!/usr/bin/env bash
# Test double for the docker CLI. Records calls and acts out scenarios from $HERE/../scenario.
HERE="$(cd "$(dirname "$0")/.." && pwd)"
SCENARIO="$HERE/scenario"
get() { grep -E "^$1=" "$SCENARIO" 2>/dev/null | head -1 | cut -d= -f2-; }
code() { local v; v="$(get "$1")"; echo "${v:-0}"; }
printf '%s\n' "$*" >> "$HERE/calls.log"

sub="$1"; shift
case "$sub" in
  pull) echo "fake pull $1"; exit "$(code PULL_EXIT)";;
  stop) echo "stop $*" >> "$HERE/stops.log"; exit 0;;
  run) ;;
  *) echo "fake docker: unsupported $sub" >&2; exit 2;;
esac

reports=""; forwarded=(); image_idx=-1; args=("$@")
for ((i=0; i<${#args[@]}; i++)); do
  a="${args[$i]}"
  if [[ "$a" == "-v" ]]; then
    m="${args[$((i+1))]}"; host="${m%%:*}"; rest="${m#*:}"; cont="${rest%%:*}"
    [[ "$cont" == "/app/reports" ]] && reports="$host"
  elif [[ "$a" == "-e" ]]; then
    e="${args[$((i+1))]}"; [[ "$e" != *=* ]] && forwarded+=("$e")
  elif [[ "$a" == levoai/* && $image_idx -lt 0 ]]; then
    image_idx=$i
  fi
done
cmd="${args[$((image_idx+1))]}"
for name in "${forwarded[@]}"; do printf '%s=%s\n' "$name" "${!name}" >> "$HERE/env-$cmd.log"; done
# A scanner that echoes the secrets it received (also as a last line without a newline).
if [[ "$(get ECHO_SECRETS)" == 1 && "$cmd" != login ]]; then
  echo "debug key=$LEVOAI_AUTH_KEY password=$LEVOAI_PASSWORD token=$LEVOAI_TOKEN"
  printf 'tail password=%s' "$LEVOAI_PASSWORD"
fi

case "$cmd" in
  login)  echo "fake login"; exit "$(code LOGIN_EXIT)";;
  logout) exit 0;;
  scan)
    echo "fake scan of ${args[$((image_idx+2))]}"
    s="$(get SCAN_SLEEP)"; [[ -n "$s" ]] && sleep "$s"
    r="$(get SCAN_REPORT)"; [[ -n "$r" && "$r" != none ]] && cp "$r" "$reports/scan-report.json"
    exit "$(code SCAN_EXIT)";;
  remote-scan)
    echo "fake remote-scan"
    r="$(get REMOTE_REPORT)"; [[ -n "$r" && "$r" != none ]] && cp "$r" "$reports/scan-report.json"
    exit "$(code REMOTE_EXIT)";;
  *) echo "fake docker: unknown command $cmd" >&2; exit 2;;
esac
