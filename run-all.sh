#!/usr/bin/env bash
# Runs everything end to end:
#   1. all backend tests (output in build-log.txt); stops here if any fail
#   2. starts Postgres, Redis, RabbitMQ, Prometheus, Grafana and Jaeger (docker compose)
#   3. starts the app in the background (output in app-log.txt) and waits until it's healthy
#   4. runs the load-test experiment, waiting room on vs off (output in experiment-log.txt)
#   5. stops the app (the Docker services keep running so you can look at Grafana)
#
#   bash run-all.sh
set -uo pipefail
cd "$(dirname "$0")"

echo "== 1/4 Running the tests (a few minutes) =="
if ! bash run-tests.sh > /dev/null 2>&1; then
  echo "Tests failed. Details are in build-log.txt. Tell Claude \"done\" and it will read the log."
  exit 1
fi
echo "All tests passed."

echo "== 2/4 Starting the infrastructure =="
docker compose up -d || { echo "docker compose failed. Is Docker Desktop running?"; exit 1; }
for _ in $(seq 1 30); do
  docker compose exec -T postgres pg_isready -U seatrush -d seatrush >/dev/null 2>&1 && break
  sleep 2
done

echo "== 3/4 Starting the app =="
mvn -q spring-boot:run > app-log.txt 2>&1 &
APP_PID=$!
trap 'kill $APP_PID 2>/dev/null; pkill -f "com.seatrush.SeatRushApplication" 2>/dev/null' EXIT
for _ in $(seq 1 90); do
  curl -sf http://localhost:8080/actuator/health >/dev/null 2>&1 && break
  if ! kill -0 $APP_PID 2>/dev/null; then
    echo "The app stopped while starting. Details are in app-log.txt."
    exit 1
  fi
  sleep 2
done
curl -sf http://localhost:8080/actuator/health >/dev/null || { echo "The app didn't become healthy. See app-log.txt."; exit 1; }
echo "App is up."

echo "== 4/4 Load-test experiment (about a minute) =="
if ! command -v k6 >/dev/null; then
  echo "Installing k6 with Homebrew..."
  brew install k6 || { echo "Couldn't install k6. Install it with: brew install k6"; exit 1; }
fi
bash load/run-experiment.sh 2>&1 | tee experiment-log.txt

echo
echo "Done. Tell Claude \"done\" and it will read the results."
echo "Grafana (still running): http://localhost:3000, dashboard \"Seat Rush\" (admin / admin)"
