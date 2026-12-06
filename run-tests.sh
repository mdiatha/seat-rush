#!/bin/bash
# Checks your tools, runs the seat-rush test suite, and writes everything to build-log.txt
# so it can be read back without copy-pasting. Usage: bash run-tests.sh
cd "$(dirname "$0")" || exit 1
LOG="build-log.txt"
exec > >(tee "$LOG") 2>&1

echo "== seat-rush test run: $(date) =="
echo
echo "== Java (needs 21+) =="
if command -v java >/dev/null; then java -version 2>&1 | head -1; else echo "MISSING: java  ->  brew install openjdk@21"; fi
echo
echo "== Maven =="
if command -v mvn >/dev/null; then mvn -v 2>&1 | head -1; else echo "MISSING: maven  ->  brew install maven"; fi
echo
echo "== Docker (the tests start real Postgres and RabbitMQ containers) =="
if ! command -v docker >/dev/null; then
  echo "MISSING: docker  ->  install Docker Desktop: https://www.docker.com/products/docker-desktop/"
elif ! docker info >/dev/null 2>&1; then
  echo "NOT RUNNING: open the Docker Desktop app, wait until it says running, then rerun this script"
else
  echo "running (server $(docker version --format '{{.Server.Version}}'))"
fi
echo

if ! command -v mvn >/dev/null || ! command -v docker >/dev/null || ! docker info >/dev/null 2>&1; then
  echo "== Stopped: fix the items above, then run:  bash run-tests.sh =="
  exit 1
fi

echo "== mvn test =="
mvn -B test
STATUS=$?
echo
echo "== finished with exit code $STATUS (0 = all tests passed) =="
exit $STATUS
