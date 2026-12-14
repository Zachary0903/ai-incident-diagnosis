#!/usr/bin/env bash
# Run fault scenarios end to end: break the lab on purpose, let the agent diagnose it, repair the lab.
#
#   scripts/run-scenario.sh F03                      # one fault, one diagnosis
#   scripts/run-scenario.sh F01 F03 F04              # all on together, one diagnosis per symptom
#   scripts/run-scenario.sh F03 --yes                # don't ask before spending API credit
#   scripts/run-scenario.sh F03 --no-diagnosis       # faults only, no model, free
#   scripts/run-scenario.sh F03 --warmup 15 --hold 5 # minutes; defaults are 10 and 5
#
# The flow, and why each step is there:
#
#   1. Warm up      Wait while the load generator sends healthy traffic. The agent needs a "before" to
#                   compare with, and start-up noise or an earlier fault must age out of its window.
#   2. Check        Stop unless the lab is healthy: no fault on, no Kafka backlog, normal order rate,
#                   no 5xx, normal latency. Otherwise the agent could be diagnosing something else.
#   3. Faults on    Run each scenario's `trigger` commands (scenarios/Fxx-*.yaml).
#   4. Hold         Wait for the symptoms to develop.
#   5. Diagnose     One scripts/diagnose.sh run per scenario, given only its `symptom`, never the cause.
#                   All of them get the same window: half healthy, half faulty.
#   6. Faults off   Run the `recover` commands. This also happens on errors and Ctrl+C.
#
# The script does not grade the answers. Compare the run logs in runs/ with `root_cause` and
# `expected_evidence` in the scenario files. Those fields are never shown to the agent.
#
# Change messages stay visible to the agent for 3 hours, so repeating a scenario sooner shows it the
# same deploy twice. Step 2 lists the changes it can still see.
#
# Needs the lab running (docker compose up -d) and the PC awake: the run aborts if the clock jumps.
# The API key comes from ANTHROPIC_API_KEY, or else from the file ~/.incident-lab-key.
set -euo pipefail
cd "$(dirname "$0")/.."

PROMETHEUS="${PROMETHEUS_URL:-http://localhost:9090}"
warmup=10 hold=5 ask=true diagnose=true ids=()

usage() { sed -n '3,8p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 1; }
log()   { echo "[$(date -u +%H:%M:%S)] $*"; }
die()   { log "STOPPED: $*" >&2; exit 2; }

while (( $# )); do
  case "$1" in
    --yes)          ask=false ;;
    --no-diagnosis) diagnose=false ;;
    --warmup)       warmup="${2:-}"; shift ;;
    --hold)         hold="${2:-}"; shift ;;
    F[0-9][0-9])    ids+=("$1") ;;
    *)              usage ;;
  esac
  shift || usage
done
[[ ${#ids[@]} -gt 0 && "$warmup" =~ ^[0-9]+$ && "$hold" =~ ^[1-9][0-9]*$ ]] || usage

# ---------------------------------------------------------------- scenario files

scenario_file() {
  local files=(scenarios/"$1"-*.yaml)
  [[ -f "${files[0]}" ]] || die "no scenario file for $1"
  echo "${files[0]}"
}
# value of a top-level `key: "text"` line
field()    { tr -d '\r' < "$(scenario_file "$1")" | sed -nE "s/^$2: *\"?([^\"]*)\"?\$/\1/p"; }
# the commands listed under `trigger:` or `recover:`, one per line, without trailing comments
commands() { tr -d '\r' < "$(scenario_file "$1")" | awk -v key="$2:" '
               $0 == key { on = 1; next }
               on && /^  - / { sub(/^  - /, ""); sub(/ +#.*$/, ""); print; next }
               { on = 0 }'; }
run_commands() {
  local cmd
  while IFS= read -r cmd; do
    log "\$ $cmd"
    bash -c "$cmd" < /dev/null || return 1
  done < <(commands "$1" "$2")
}

# ---------------------------------------------------------------- waiting and checking

# Short sleeps, so a PC that went to sleep is noticed: telemetry would have a hole in it.
wait_until() {
  local before
  while (( $(date +%s) < $1 )); do
    before=$(date +%s)
    sleep 5
    (( $(date +%s) - before <= 60 )) || die "the clock jumped; did the PC go to sleep?"
  done
}

# single value of an instant PromQL query, empty if there is no data
prom() {
  curl -sS "$PROMETHEUS/api/v1/query" --data-urlencode "query=$1" \
    | sed -nE 's/.*"value":\[[0-9.]+,"([^"]+)"\].*/\1/p'
}

LAG='sum(kafka_consumergroup_lag{consumergroup="notification-service"})'
ORDERS='http_server_request_duration_seconds_count{service_name="order-service",http_route="/orders"'
BUCKETS='http_server_request_duration_seconds_bucket{service_name="order-service",http_route="/orders"}'

check_baseline() {
  local s faults="" lag ok bad p95
  for s in order inventory notification; do
    faults+="$(scripts/fault.sh "$s" list) " || die "$s-service is not reachable; is the lab running?"
  done
  [[ "$faults" != *true* ]] || die "a fault is already on: $faults"

  lag=$(prom "$LAG")
  ok=$(prom "sum(rate($ORDERS,http_response_status_code=\"201\"}[5m]))")
  bad=$(prom "sum(increase($ORDERS,http_response_status_code=~\"5..\"}[5m])) or vector(0)")
  p95=$(prom "1000 * histogram_quantile(0.95, sum by (le) (rate($BUCKETS[5m])))")
  log "baseline (last 5 min): backlog=${lag:-no data} orders/s=${ok:-no data} 5xx=${bad:-no data} p95=${p95:-no data} ms"
  awk -v l="$lag" -v o="$ok" -v b="$bad" -v p="$p95" 'BEGIN {
      exit !(l != "" && o != "" && b != "" && p != "" && l < 50 && o > 3 && b < 1 && p < 150) }' \
    || die "the lab is not healthy (need backlog < 50, orders/s > 3, 5xx < 1, p95 < 150 ms)"

  log "changes the agent can still see from the last 3 hours:"
  scripts/diagnose.sh --tool list_recent_changes --input '{}' --since 10m | sed 's/^/    /'
}

recover() {
  trap - EXIT INT TERM
  local id failed=false
  for id in "${ids[@]}"; do run_commands "$id" recover || failed=true; done
  if $failed; then log "WARNING: recovery failed, check with: scripts/fault.sh <service> list"; else log "faults off"; fi
}

# ---------------------------------------------------------------- the run

for id in "${ids[@]}"; do
  scenario_file "$id" > /dev/null   # stops here if there is no such scenario
  symptom=$(field "$id" symptom)
  [[ -n "$symptom" ]] || die "$id has no symptom"
  [[ -n "$(commands "$id" trigger)" && -n "$(commands "$id" recover)" ]] || die "$id has no trigger or recover commands"
  echo "$id  \"$symptom\""
  commands "$id" trigger | sed 's/^/     on:  /'
  commands "$id" recover | sed 's/^/     off: /'
done
echo "Plan: $warmup min healthy traffic, faults on for $hold min, $($diagnose && echo "${#ids[@]} paid diagnosis run(s)" || echo "no diagnosis"), faults off."

if $diagnose; then
  if [[ -z "${ANTHROPIC_API_KEY:-}" && -f ~/.incident-lab-key ]]; then
    ANTHROPIC_API_KEY="$(cat ~/.incident-lab-key)"
  fi
  [[ -n "${ANTHROPIC_API_KEY:-}" ]] || die "no API key (ANTHROPIC_API_KEY or ~/.incident-lab-key)"
  export ANTHROPIC_API_KEY
  if $ask; then
    read -r -p "This spends API credit. Continue? [y/N] " answer || answer=n
    [[ "$answer" == [yY]* ]] || { echo "Nothing was changed."; exit 0; }
  fi
fi

log "warming up for $warmup min"
wait_until $(( $(date +%s) + warmup * 60 ))
check_baseline

trap recover EXIT
trap 'exit 130' INT TERM
for id in "${ids[@]}"; do run_commands "$id" trigger || die "could not turn on $id"; done
log "faults on, holding for $hold min"
wait_until $(( $(date +%s) + hold * 60 ))

now=$(date +%s)
start=$(date -u -d "@$(( now - 2 * hold * 60 ))" +%Y-%m-%dT%H:%M:%SZ)
end=$(date -u -d "@$now" +%Y-%m-%dT%H:%M:%SZ)
log "window $start .. $end, backlog=$(prom "$LAG")"

if $diagnose; then
  label=$(IFS=+; echo "${ids[*]}")
  for id in "${ids[@]}"; do
    name=$id
    (( ${#ids[@]} == 1 )) || name="${id}_of_$label"
    scripts/diagnose.sh --symptom "$(field "$id" symptom)" --start "$start" --end "$end" --label "$name" \
      || log "WARNING: the $id diagnosis failed"
  done
fi
