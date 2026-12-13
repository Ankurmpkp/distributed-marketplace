#!/usr/bin/env bash
# Runs the checkout load test against the Docker Compose stack, then verifies invariants.
#   VUS=100 DURATION=60s STOCK=1000000 ./loadtest/run.sh
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=loadtest/out/$(date +%Y%m%d-%H%M%S)-vus${VUS:-100}
mkdir -p "$OUT"
NET=${NET:-$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$(docker compose ps -q order-service)")}

docker run --rm --network "$NET" -u "$(id -u)" \
  -v "$PWD/loadtest:/scripts:ro" -v "$PWD/$OUT:/out" \
  -e VUS="${VUS:-100}" -e DURATION="${DURATION:-60s}" -e STOCK="${STOCK:-1000000}" \
  grafana/k6:latest run --quiet /scripts/checkout.js 2>&1 | tee "$OUT/k6.log"

python3 loadtest/verify.py "$OUT/k6.log" | tee "$OUT/verify.txt"
echo "results in $OUT"
