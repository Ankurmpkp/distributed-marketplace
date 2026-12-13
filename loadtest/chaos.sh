#!/usr/bin/env bash
# Kills the Raft leader in the middle of a load test, then checks that no confirmed order was
# lost and nothing was oversold, and that the killed node catches up after it restarts.
#   VUS=100 DURATION=60s KILL_AFTER=20 ./loadtest/chaos.sh
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=loadtest/out/$(date +%Y%m%d-%H%M%S)-chaos
mkdir -p "$OUT"
NET=${NET:-$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$(docker compose ps -q order-service)")}

leader() {
  for i in 1 2 3; do
    port=$((9100 + i))
    if curl -fs "localhost:$port/status" | grep -q '"role":"LEADER"'; then echo "ledger-$i"; return; fi
  done
}

docker run --rm --network "$NET" -u "$(id -u)" \
  -v "$PWD/loadtest:/scripts:ro" -v "$PWD/$OUT:/out" \
  -e VUS="${VUS:-100}" -e DURATION="${DURATION:-60s}" -e STOCK="${STOCK:-1000000}" \
  grafana/k6:latest run --quiet /scripts/checkout.js > "$OUT/k6.log" 2>&1 &
K6=$!

sleep "${KILL_AFTER:-20}"
VICTIM=$(leader)
echo "$(date +%T) killing Raft leader $VICTIM (SIGKILL, no clean shutdown)" | tee "$OUT/chaos.txt"
docker compose kill -s SIGKILL "$VICTIM" >/dev/null
for _ in $(seq 1 50); do
  NEW=$(leader || true)
  if [ -n "$NEW" ]; then echo "$(date +%T) new leader: $NEW" | tee -a "$OUT/chaos.txt"; break; fi
  sleep 0.2
done

wait $K6 || true
grep -v CONFIRMED "$OUT/k6.log" | tail -8
python3 loadtest/verify.py "$OUT/k6.log" | tee "$OUT/verify.txt"
RESULT=${PIPESTATUS[0]}

echo "$(date +%T) restarting $VICTIM" | tee -a "$OUT/chaos.txt"
docker compose start "$VICTIM" >/dev/null
sleep 10
for i in 1 2 3; do curl -fs "localhost:$((9100 + i))/status"; echo; done | tee -a "$OUT/chaos.txt"
echo "results in $OUT"
exit "$RESULT"
