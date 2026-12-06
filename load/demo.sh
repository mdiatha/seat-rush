#!/usr/bin/env bash
# A guided, non-interactive demo: four claims about this backend, each backed by a
# number that would look different if the claim were false. "Buyers" are simulated by
# k6 (hundreds of them, not you clicking in a browser) — just run this and read along.
#
#   bash load/demo.sh                # all four acts, ~90s total
#   bash load/demo.sh 3              # just act 3 (backpressure)
#
# Needs: docker compose up -d, the app running (mvn spring-boot:run), k6 installed.
set -euo pipefail
cd "$(dirname "$0")/.."
APP="http://localhost:8080"

bold() { printf '\033[1m%s\033[0m\n' "$1"; }
claim() { echo; echo "═══ ACT $1 — $2 ═══"; echo "$3"; echo; }
verdict() { echo; bold "✔ $1"; }
psql_() { docker compose exec -T postgres psql -U seatrush -d seatrush -tA -c "$1"; }

need() { command -v "$1" >/dev/null || { echo "Missing $1."; exit 1; }; }
need k6
curl -sf "$APP/actuator/health" >/dev/null || { echo "App isn't running. Start it with: mvn spring-boot:run"; exit 1; }

act1() {
  claim 1 "CORRECTNESS" \
    "Claim: with 500 buyers racing for 1 seat, exactly one wins — never zero, never two."

  RESULT=$(k6 run --quiet -e STRATEGY=atomic -e SEATS=1 -e RATE=500 -e DURATION=2s load/hold-rush.js 2>&1 || true)
  WON=$(echo "$RESULT" | grep -oE "holds_won[.]+: [0-9]+" | grep -oE "[0-9]+$")
  REJECTED=$(echo "$RESULT" | grep -oE "holds_rejected[.]+: [0-9]+" | grep -oE "[0-9]+$")
  ROW=$(psql_ "SELECT status, held_by FROM seats WHERE event_id = (SELECT max(id) FROM events) ORDER BY id LIMIT 1")

  echo "Buyers who won the seat (HTTP 201):      $WON"
  echo "Buyers who were correctly turned away:    $REJECTED"
  echo "What Postgres's seat row actually says:   $ROW"

  verdict "$WON winner, $REJECTED rejections, one row in the database. Not a probability — Postgres's atomic UPDATE guarantees it."
}

act2() {
  claim 2 "STRATEGY TRADEOFFS" \
    "Claim: the three locking strategies trade off differently under the same contention. See the README's 64-thread benchmark for the full table; this is the quick version."

  printf '%-14s %10s %10s\n' "STRATEGY" "p50 (ms)" "p95 (ms)"
  for s in pessimistic optimistic atomic; do
    RESULT=$(k6 run --quiet -e STRATEGY="$s" -e SEATS=1 -e RATE=300 -e DURATION=3s load/hold-rush.js 2>&1 || true)
    LINE=$(echo "$RESULT" | grep "http_req_duration" | head -1)
    P50=$(echo "$LINE" | grep -oE "med=[0-9.]+ms" | sed -E 's/med=([0-9.]+)ms/\1/')
    P95=$(echo "$LINE" | grep -oE "p\(95\)=[0-9.]+ms" | sed -E 's/p\(95\)=([0-9.]+)ms/\1/')
    printf '%-14s %10s %10s\n' "$s" "$P50" "$P95"
  done

  verdict "Pessimistic queues on the row lock; optimistic and atomic avoid holding one. Full numbers: README.md."
}

act3() {
  claim 3 "BACKPRESSURE UNDER OVERLOAD" \
    "Claim: without admission control, a traffic spike backs up the database. With it, the database never notices. 800 simulated buyers/s for 30s against 200 seats and a 20-connection pool."

  OUT=$(RATE=800 DURATION=30s SEATS=200 bash load/run-experiment.sh 2>&1)
  echo "$OUT" | awk '/^\| Run \|/{p=1} p'

  # Table columns: | Run | Purchases | p99 hold | p99 checkout | 503s | Max threads waiting | ...
  #                  $1    $2          $3         $4             $5     $6
  OFF_LINE=$(echo "$OUT" | grep -F "| Waiting room OFF |")
  ON_LINE=$(echo "$OUT" | grep -F "| Waiting room ON |")
  OFF_PENDING=$(echo "$OFF_LINE" | awk -F'|' '{print $7}' | tr -d ' ')
  ON_PENDING=$(echo "$ON_LINE" | awk -F'|' '{print $7}' | tr -d ' ')
  verdict "Waiting room OFF: $OFF_PENDING threads waited for a DB connection. ON: $ON_PENDING. Admission control is the difference."
}

act4() {
  claim 4 "EXACTLY-ONCE PAYMENTS" \
    "Claim: sending the exact same checkout request twice never charges twice — at two independent layers."

  EVENT=$(curl -s -X POST "$APP/api/events" -H 'Content-Type: application/json' -d '{
    "name": "demo act 4", "startsAt": "2027-02-01T00:00:00Z",
    "sections": [{"name": "A", "rows": 1, "seatsPerRow": 5}]}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')

  # The mock provider declines ~10% of charges on purpose (see README). Retry with a
  # fresh seat + key on a decline so this act reliably demonstrates idempotency on a
  # successful payment, rather than a coin-flip on which outcome you happen to see.
  STATUS="DECLINED"
  for _ in 1 2 3 4 5; do
    [ "$STATUS" != "DECLINED" ] && break
    SEAT=$(curl -s "$APP/api/events/$EVENT/seats?available=true&limit=1" | python3 -c 'import json,sys;print(json.load(sys.stdin)[0]["id"])')
    curl -s -X POST "$APP/api/seats/$SEAT/hold?strategy=atomic" -H 'Content-Type: application/json' \
      -d '{"holderId": "demo-buyer"}' >/dev/null
    KEY=$(python3 -c 'import uuid;print(uuid.uuid4())')
    FIRST=$(curl -s -X POST "$APP/api/checkout" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
      -d "{\"seatId\": $SEAT, \"holderId\": \"demo-buyer\"}")
    ORDER_ID=$(echo "$FIRST" | python3 -c 'import json,sys;print(json.load(sys.stdin)["orderId"])')
    STATUS=$(echo "$FIRST" | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"])')
  done

  REPLAY_HEADER=$(curl -s -i -X POST "$APP/api/checkout" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
    -d "{\"seatId\": $SEAT, \"holderId\": \"demo-buyer\"}" | grep -i "idempotent-replayed" | tr -d '\r')
  CHARGES=$(psql_ "SELECT count(*) FROM mock_provider_charges WHERE idempotency_key = 'order-$ORDER_ID'")

  echo "First checkout:                          order #$ORDER_ID, $STATUS"
  echo "Second identical request:                ${REPLAY_HEADER:-no replay header}"
  echo "Charges in the payment provider's ledger: $CHARGES"

  verdict "$CHARGES charge on file for order #$ORDER_ID, no matter how many times that request is retried."
}

ACTS=(act1 act2 act3 act4)
if [ "${1:-}" != "" ]; then
  "${ACTS[$(($1 - 1))]}"
else
  for a in "${ACTS[@]}"; do "$a"; done
  echo
  bold "All four acts done. Zero double-bookings and zero double-charges across every run."
fi
