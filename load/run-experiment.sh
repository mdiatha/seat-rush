#!/usr/bin/env bash
# Runs the milestone 5 experiment end to end and writes a results table.
#
#   bash load/run-experiment.sh                 # 1,000 buyers for 300 seats
#   RATE=200 DURATION=60s SEATS=2000 bash load/run-experiment.sh
#
# Needs: docker compose up -d, the app running (mvn spring-boot:run), and k6 (brew install k6).
# Runs the same flash sale twice, waiting room ON then OFF, and for each run records:
#   - p99 latency of holds and checkouts (from k6)
#   - 503s, and the most threads that were waiting for a database connection (from Prometheus)
#   - purchases, and double-bookings (checked directly in Postgres; must be 0)
set -euo pipefail
cd "$(dirname "$0")/.."

RATE="${RATE:-50}"
DURATION="${DURATION:-20s}"
SEATS="${SEATS:-300}"
APP="${BASE_URL:-http://localhost:8080}"
PROM="http://localhost:9090"
OUT="load/results"
STAMP="$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

need() { command -v "$1" >/dev/null || { echo "Missing $1. $2"; exit 1; }; }
need k6 "Install it with: brew install k6"
need python3 "Install Python 3."
curl -sf "$APP/actuator/health" >/dev/null || { echo "The app isn't running at $APP. Start it with: mvn spring-boot:run"; exit 1; }
curl -sf "$PROM/-/ready" >/dev/null || { echo "Prometheus isn't running. Start everything with: docker compose up -d"; exit 1; }

# Asks Prometheus for one number at the end of a run window.
prom() {
  python3 - "$PROM" "$1" <<'PY'
import json, sys, urllib.parse, urllib.request
url = sys.argv[1] + "/api/v1/query?" + urllib.parse.urlencode({"query": sys.argv[2]})
result = json.load(urllib.request.urlopen(url))["data"]["result"]
print(round(float(result[0]["value"][1])) if result else 0)
PY
}

run() {
  local mode="$1"
  echo
  echo "=== Flash sale with the waiting room $mode: $RATE buyers/s for $DURATION, $SEATS seats ==="
  local start end window
  start=$(date +%s)
  k6 run --quiet -e WAITING_ROOM="$mode" -e RATE="$RATE" -e DURATION="$DURATION" -e SEATS="$SEATS" \
    -e BASE_URL="$APP" --summary-export "$OUT/$STAMP-$mode.json" load/flash-sale.js || true
  sleep 6   # let Prometheus scrape the last few seconds (it scrapes every 5 s)
  end=$(date +%s)
  window="$((end - start))s"
  echo "$(prom "sum(increase(http_server_requests_seconds_count{status=\"503\"}[$window]))")" > "$OUT/.503-$mode"
  echo "$(prom "max_over_time(sum(hikaricp_connections_pending)[$window:5s])")" > "$OUT/.pending-$mode"
}

run on
run off

DOUBLE_BOOKED=$(docker compose exec -T postgres psql -U seatrush -d seatrush -tA -c \
  "SELECT count(*) FROM (SELECT seat_id FROM orders WHERE status = 'CONFIRMED' GROUP BY seat_id HAVING count(*) > 1) d" \
  2>/dev/null || echo "?")

python3 - "$OUT" "$STAMP" "$RATE" "$DURATION" "$SEATS" "$DOUBLE_BOOKED" <<'PY'
import json, pathlib, sys
out, stamp, rate, duration, seats, double = sys.argv[1:]
out = pathlib.Path(out)

def metric(summary, name, field):
    m = summary["metrics"].get(name)
    if not m:
        return None
    return m.get(field, m.get("count"))

def ms(v):
    return "n/a" if v is None else f"{v:.0f} ms"

rows = []
for mode in ("on", "off"):
    s = json.loads((out / f"{stamp}-{mode}.json").read_text())
    rows.append({
        "mode": f"Waiting room {mode.upper()}",
        "hold_p99": ms(metric(s, "http_req_duration{name:hold}", "p(99)")),
        "checkout_p99": ms(metric(s, "http_req_duration{name:checkout}", "p(99)")),
        "purchases": int(metric(s, "purchases_confirmed", "count") or 0),
        "busy": int(metric(s, "server_busy", "count") or 0),
        "e503": (out / f".503-{mode}").read_text().strip(),
        "pending": (out / f".pending-{mode}").read_text().strip(),
        "wait_p99": "n/a" if mode == "off" else f"{(metric(s, 'queue_wait_seconds', 'p(99)') or 0):.0f} s",
    })

lines = [
    f"## Flash sale results ({stamp})",
    "",
    f"{rate} buyers/s for {duration}, {seats} seats. Double-bookings across all runs: **{double}**",
    "",
    "| Run | Purchases | p99 hold | p99 checkout | 503s | Max threads waiting for a DB connection | p99 time in line |",
    "|---|---|---|---|---|---|---|",
]
for r in rows:
    lines.append(f"| {r['mode']} | {r['purchases']} | {r['hold_p99']} | {r['checkout_p99']} | {r['e503']} | {r['pending']} | {r['wait_p99']} |")
report = "\n".join(lines) + "\n"
(out / f"{stamp}.md").write_text(report)
print()
print(report)
print(f"Saved to {out}/{stamp}.md")
PY
rm -f "$OUT"/.503-* "$OUT"/.pending-*
