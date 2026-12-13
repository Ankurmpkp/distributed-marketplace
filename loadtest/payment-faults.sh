#!/usr/bin/env bash
# Runs the load test while the payment provider fails a share of charges (default 30%), to show
# the circuit breaker and compensation (stock released, charge voided) under load.
#   FAILURE_RATE=0.3 VUS=50 DURATION=30s ./loadtest/payment-faults.sh
set -euo pipefail
cd "$(dirname "$0")/.."
curl -fs -XPUT localhost:8083/admin/faults -H 'Content-Type: application/json' \
  -d "{\"latencyMs\":20,\"failureRate\":${FAILURE_RATE:-0.3},\"down\":false}" >/dev/null
trap 'curl -fs -XPUT localhost:8083/admin/faults -H "Content-Type: application/json" -d "{\"latencyMs\":20,\"failureRate\":0,\"down\":false}" >/dev/null' EXIT
./loadtest/run.sh
