#!/usr/bin/env bash
# Run the diagnosis agent against the lab. Builds it first (Maven in Docker) if the sources changed.
#
#   scripts/diagnose.sh --symptom "orders failing with 503" --since 15m --label F05          # Claude
#   scripts/diagnose.sh --provider ollama --agent.model=<pulled model> --symptom "..."       # local model
#   scripts/diagnose.sh --symptom "..." --start 2026-11-24T00:10:00Z --end 2026-11-24T00:22:00Z
#   scripts/diagnose.sh --tools-only --since 15m                       # every tool, no model needed
#   scripts/diagnose.sh --tool search_logs --input '{"min_level":"error"}' --since 30m
#
# Claude needs ANTHROPIC_API_KEY; Ollama must be running on this machine (port 11434).
# The agent needs Java 21: the local java is used if it is 21+, otherwise a Java 21 container
# on the lab's Docker network. Each diagnosis writes a JSON run log to runs/.
set -euo pipefail
cd "$(dirname "$0")/.."

src="$(pwd -W 2>/dev/null || pwd)"   # Git Bash on Windows needs D:/... for Docker mounts
jar=diagnosis-agent/target/diagnosis-agent.jar
if [[ ! -f "$jar" || -n "$(find diagnosis-agent/src diagnosis-agent/pom.xml pom.xml -newer "$jar" -print -quit)" ]]; then
  echo "Building diagnosis-agent..." >&2
  MSYS_NO_PATHCONV=1 docker run --rm -v "$src:/src" -v incident-lab-m2:/root/.m2 -w /src \
    maven:3.9.11-eclipse-temurin-21 mvn -B -q -pl diagnosis-agent -am package -DskipTests
fi

java_major() { java -version 2>&1 | sed -nE '1s/.*version "([0-9]+).*/\1/p'; }
if command -v java >/dev/null && [[ "$(java_major)" -ge 21 ]]; then
  exec java -jar "$jar" "$@"
fi

# Inside the container the backends are reached by their Compose service name, and Ollama on the host.
MSYS_NO_PATHCONV=1 exec docker run --rm -i --network incident-lab_default \
  -v "$src:/work" -w /work \
  -e ANTHROPIC_API_KEY \
  -e LOKI_URL=http://lgtm:3100 -e TEMPO_URL=http://lgtm:3200 -e PROMETHEUS_URL=http://lgtm:9090 \
  -e OLLAMA_BASE_URL="${OLLAMA_BASE_URL:-http://host.docker.internal:11434}" \
  eclipse-temurin:21-jre java -jar "$jar" "$@"
