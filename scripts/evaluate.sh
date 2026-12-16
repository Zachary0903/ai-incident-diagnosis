#!/usr/bin/env bash
# Grade the rule-based baseline and the agent on the recorded incidents in evaluation/cases.yaml.
#
#   scripts/evaluate.sh                              # run the baseline, then grade everything; free
#   scripts/evaluate.sh --report                     # only grade the runs that are already there; free
#   scripts/evaluate.sh --report --runs runs         # the same for another directory of run logs; free
#   scripts/evaluate.sh --agent --repeat 3           # run the agent 3 times per case; costs money, asks first
#   scripts/evaluate.sh --agent --cases F01,F02      # only some cases
#   scripts/evaluate.sh --agent --yes                # don't ask before spending money
#
# Nothing is broken on purpose here: both replay stored telemetry, with the same symptom and window.
# Run logs go to runs/eval/ and the table to evaluation/results.md (not for --cases or --runs).
# Answers are graded by fixed rules, the `expected` block of each scenario file. No model is involved.
#
# The API key comes from ANTHROPIC_API_KEY, or else from the file ~/.incident-lab-key.
set -euo pipefail
cd "$(dirname "$0")/.."

mode=rules repeat=1 cases="" ask=true args=()
usage() { sed -n '4,9p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 1; }
while (( $# )); do
  case "$1" in
    --agent)  mode=agent ;;
    --report) mode=report ;;
    --yes)    ask=false ;;
    --repeat) repeat="${2:-}"; shift ;;
    --cases)  cases="${2:-}"; [[ -n "$cases" ]] || usage; args+=(--cases "$cases"); shift ;;
    --runs)   [[ -n "${2:-}" ]] || usage; args+=(--runs "$2"); shift ;;
    *)        usage ;;
  esac
  shift || usage
done
[[ "$repeat" =~ ^[1-9][0-9]*$ ]] || usage

if [[ "$mode" == agent ]]; then
  if [[ -n "$cases" ]]; then n=$(tr ',' '\n' <<< "$cases" | grep -c . || true); else n=$(grep -cE '^ *- \{id:' evaluation/cases.yaml || true); fi
  (( n > 0 )) || { echo "No cases to run: check --cases or evaluation/cases.yaml." >&2; exit 1; }
  total=$(( n * repeat ))
  if [[ "$ask" == true ]]; then
    # 12 earlier runs cost $0.02 to $0.10 each, $0.06 on average
    read -r -p "This makes $total paid agent runs, about \$$(awk -v n="$total" 'BEGIN { printf "%.2f", n * 0.06 }'). Continue? [y/N] " answer
    [[ "$answer" == [yY]* ]] || exit 1
  fi
  if [[ -z "${ANTHROPIC_API_KEY:-}" && -f ~/.incident-lab-key ]]; then
    ANTHROPIC_API_KEY="$(tr -d '\r\n' < ~/.incident-lab-key)"
    export ANTHROPIC_API_KEY
  fi
fi
exec scripts/diagnose.sh --evaluate "$mode" --repeat "$repeat" ${args[@]+"${args[@]}"}
