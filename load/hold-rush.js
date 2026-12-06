// k6 load test: many buyers racing for seats over HTTP.
//
//   k6 run load/hold-rush.js                                   # defaults below
//   k6 run -e STRATEGY=pessimistic -e SEATS=50 -e RATE=800 load/hold-rush.js
//
// Env vars:
//   BASE_URL   API address               (default http://localhost:8080)
//   STRATEGY   pessimistic|optimistic|atomic (default atomic)
//   SEATS      seats in the event; fewer seats = more contention (default 500)
//   RATE       new hold requests per second (default 500)
//   DURATION   how long to sustain that rate (default 30s)
//
// Uses an arrival-rate executor: requests keep arriving at RATE per second whether or
// not the server keeps up, like real traffic. (A fixed number of virtual users would
// slow down when the server slows down, which hides overload.)
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const STRATEGY = __ENV.STRATEGY || 'atomic';
const SEATS = parseInt(__ENV.SEATS || '500', 10);
const RATE = parseInt(__ENV.RATE || '500', 10);
const DURATION = __ENV.DURATION || '30s';

const held = new Counter('holds_won');          // 201
const rejected = new Counter('holds_rejected'); // 409: seat already taken (expected, not an error)
const busy = new Counter('holds_busy');         // 503: lock timeout / pool exhausted
const limited = new Counter('holds_limited');   // 429: this virtual user hit its rate limit
const failed = new Counter('holds_failed');     // anything else: a real problem

export const options = {
  scenarios: {
    rush: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.min(RATE, 1000),
      maxVUs: 5000,
    },
  },
  thresholds: {
    holds_failed: ['count==0'],
  },
};

// Runs once: creates a fresh event and collects its seat ids.
export function setup() {
  const seatsPerRow = Math.min(SEATS, 200);
  const rows = Math.ceil(SEATS / seatsPerRow);
  const created = http.post(`${BASE_URL}/api/events`, JSON.stringify({
    name: `k6 rush ${STRATEGY} ${new Date().toISOString()}`,
    startsAt: '2027-06-01T00:00:00Z',
    sections: [{ name: 'GA', rows, seatsPerRow }],
  }), { headers: { 'Content-Type': 'application/json' } });
  check(created, { 'event created': (r) => r.status === 201 });
  const eventId = created.json('id');

  const seats = http.get(`${BASE_URL}/api/events/${eventId}/seats?limit=1000`).json();
  return { eventId, seatIds: seats.map((s) => s.id).slice(0, SEATS) };
}

export default function (data) {
  const seatId = data.seatIds[Math.floor(Math.random() * data.seatIds.length)];
  const res = http.post(
    `${BASE_URL}/api/seats/${seatId}/hold?strategy=${STRATEGY}`,
    JSON.stringify({ holderId: `vu${__VU}-it${__ITER}` }),
    // Each virtual user is its own client, so each gets its own rate-limit bucket.
    { headers: { 'Content-Type': 'application/json', 'X-Client-Id': `vu-${__VU}` }, tags: { strategy: STRATEGY } },
  );
  if (res.status === 201) held.add(1);
  else if (res.status === 409) rejected.add(1);
  else if (res.status === 503) busy.add(1);
  else if (res.status === 429) limited.add(1);
  else failed.add(1);
}

// Runs once at the end: the seat counts should match the 201s exactly.
export function teardown(data) {
  const summary = http.get(`${BASE_URL}/api/events/${data.eventId}`).json();
  console.log(`Event ${data.eventId}: ${JSON.stringify(summary)}`);
  console.log('Check: "held" here must equal the holds_won counter. If it is lower, two buyers got the same seat.');
}
