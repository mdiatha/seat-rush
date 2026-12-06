#!/usr/bin/env bash
# A guided demo: four claims about this backend, each backed by a number that would
# look different if the claim were false. Run acts in order; read the narration aloud.
#
#   bash load/demo.sh                # all four acts
#   bash load/demo.sh 3              # just act 3 (backpressure)
#
# Needs: docker compose up -d, the app running (mvn spring-boot:run), k6 installed.
set -euo pipefail
cd "$(dirname "$0")/.."
APP="http://localhost:8080"

say() { echo; echo "────────────────────────────────────────────────────────"; echo "$1"; echo "────────────────────────────────────────────────────────"; }
psql_() { docker compose exec -T postgres psql -U seatrush -d seatrush -tA -c "$1"; }

need() { command -v "$1" >/dev/null || { echo "Missing $1."; exit 1; }; }
need k6
curl -sf "$APP/actuator/health" >/dev/null || { echo "App isn't running. Start it with: mvn spring-boot:run"; exit 1; }

act1() {
  say "ACT 1 — CORRECTNESS: can two buyers both win the same seat?
Claim: no. One atomic UPDATE decides it; everyone else gets 409, not a maybe.
500 buyers, 1 seat, fired as close to simultaneously as k6 can manage."

  k6 run --quiet -e STRATEGY=atomic -e SEATS=1 -e RATE=500 -e DURATION=2s load/hold-rush.js || true

  echo
  echo "What Postgres actually has on that seat right now:"
  psql_ "SELECT id, status, held_by FROM seats WHERE event_id = (SELECT max(id) FROM events) ORDER BY id LIMIT 1"
  echo "-> status=HELD, held_by=exactly one buyer. Not 'probably one' — the WHERE clause"
  echo "   in the UPDATE re-evaluates against the committed row, so the second writer"
  echo "   always matches zero rows. That's enforced by Postgres, not by application luck."
}

act2() {
  say "ACT 2 — STRATEGY TRADEOFFS: the three locking strategies are not interchangeable.
Running all three against the same contention pattern (1 hot seat, 64 threads)."

  for s in pessimistic optimistic atomic; do
    echo
    echo ">> $s"
    k6 run --quiet -e STRATEGY="$s" -e SEATS=1 -e RATE=300 -e DURATION=3s load/hold-rush.js 2>&1 \
      | grep -E "holds_won|holds_rejected|http_req_duration\b" || true
  done
  echo
  echo "-> pessimistic: lowest throughput, highest p99 — buyers queue on the row lock"
  echo "   while holding a pooled connection. optimistic: cheap retries, no lock held."
  echo "   atomic: one round trip, no read-then-write gap. See README for the full"
  echo "   64-thread / 3-contention-level benchmark table."
}

act3() {
  say "ACT 3 — BACKPRESSURE: what happens when way more buyers show up than seats?
Claim: with the waiting room OFF, the DB connection pool backs up and some requests
503. With it ON, admission control keeps concurrent load under the pool's capacity
and the pool never saturates — buyers wait in line instead of the database melting.
Running the same flash sale twice: 800 buyers/s for 30s, 200 seats, pool size 20."

  RATE=800 DURATION=30s SEATS=200 bash load/run-experiment.sh
  echo
  echo "-> Compare 'Max threads waiting for a DB connection' and '503s' between the two"
  echo "   rows above. OFF should show both > 0; ON should show both == 0. That gap is"
  echo "   the waiting room doing its job, not a coincidence of timing."
}

act4() {
  say "ACT 4 — EXACTLY-ONCE PAYMENTS: retries and duplicate webhooks never double-charge.
Hold a seat, then send the SAME checkout request twice with the SAME idempotency key."

  EVENT=$(curl -s -X POST "$APP/api/events" -H 'Content-Type: application/json' -d '{
    "name": "demo act 4", "startsAt": "2027-02-01T00:00:00Z",
    "sections": [{"name": "A", "rows": 1, "seatsPerRow": 1}]}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')
  SEAT=$(curl -s "$APP/api/events/$EVENT/seats?limit=1" | python3 -c 'import json,sys;print(json.load(sys.stdin)[0]["id"])')
  curl -s -X POST "$APP/api/seats/$SEAT/hold?strategy=atomic" -H 'Content-Type: application/json' \
    -d '{"holderId": "demo-buyer"}' >/dev/null

  KEY=$(python3 -c 'import uuid;print(uuid.uuid4())')
  echo
  echo "First request (key=$KEY):"
  curl -s -X POST "$APP/api/checkout" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
    -d "{\"seatId\": $SEAT, \"holderId\": \"demo-buyer\"}" | python3 -m json.tool

  echo
  echo "Exact same request again, same key:"
  curl -s -i -X POST "$APP/api/checkout" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
    -d "{\"seatId\": $SEAT, \"holderId\": \"demo-buyer\"}" | grep -i "idempotent-replayed\|HTTP/"

  ORDER_ID=$(curl -s -X POST "$APP/api/checkout" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
    -d "{\"seatId\": $SEAT, \"holderId\": \"demo-buyer\"}" | python3 -c 'import json,sys;print(json.load(sys.stdin)["orderId"])')

  echo
  echo "Two idempotency boundaries are at work here: your client Idempotency-Key"
  echo "($KEY) stopped the second HTTP request from re-running checkout at all —"
  echo "that's the 'Idempotent-Replayed: true' above. Separately, the app's own"
  echo "provider-side key (order-$ORDER_ID) is what actually stops a second charge"
  echo "from reaching the payment provider, even if checkout itself were re-run."
  echo "How many charges exist for order-$ORDER_ID in the provider's own ledger:"
  psql_ "SELECT count(*) FROM mock_provider_charges WHERE idempotency_key = 'order-$ORDER_ID'"
  echo "-> 1. Not '1, probably' — this is the row count in the provider's own table."
  echo "   A real Stripe-style retry storm would look exactly like this: one row, any"
  echo "   number of retries at any layer."
}

ACTS=(act1 act2 act3 act4)
if [ "${1:-}" != "" ]; then
  "${ACTS[$(($1 - 1))]}"
else
  for a in "${ACTS[@]}"; do "$a"; done
fi
