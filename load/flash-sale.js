// k6 load test: a full flash sale, the way real buyers experience it.
//
//   k6 run load/flash-sale.js                          # with the waiting room (default)
//   k6 run -e WAITING_ROOM=off load/flash-sale.js      # everyone rushes Postgres at once
//
// Run both and compare them in Grafana (http://localhost:3000, "Seat Rush" dashboard).
// That comparison is the point of milestone 5: same traffic, with and without admission control.
//
// Each iteration is one buyer:
//   join the waiting room -> poll until admitted -> hold a seat (retry if taken) -> pay
//
// Env vars:
//   BASE_URL       API address                                (default http://localhost:8080)
//   WAITING_ROOM   on | off                                   (default on)
//   SEATS          seats for sale                             (default 300)
//   RATE           new buyers arriving per second             (default 50)
//   DURATION       how long buyers keep arriving              (default 20s)
//   ADMIT_PER_TICK buyers admitted per second                 (default 20)
//   MAX_ACTIVE     buyers allowed to shop at once             (default 100)
//   MAX_WAIT       seconds a buyer waits in line before quitting (default 120)
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const WAITING_ROOM = (__ENV.WAITING_ROOM || 'on') !== 'off';
const SEATS = parseInt(__ENV.SEATS || '300', 10);
const RATE = parseInt(__ENV.RATE || '50', 10);
const DURATION = __ENV.DURATION || '20s';
const ADMIT_PER_TICK = parseInt(__ENV.ADMIT_PER_TICK || '20', 10);
const MAX_ACTIVE = parseInt(__ENV.MAX_ACTIVE || '100', 10);
const MAX_WAIT = parseInt(__ENV.MAX_WAIT || '120', 10);

const queueWait = new Trend('queue_wait_seconds', false);
const purchased = new Counter('purchases_confirmed');   // 201 from checkout
const pending = new Counter('purchases_pending');       // 202: payment outcome not known yet (provider timeout)
const declined = new Counter('purchases_declined');     // 402: card declined (the mock declines ~10%)
const lostRace = new Counter('holds_lost_race');        // 409 on hold: someone else got that seat first
const soldOut = new Counter('buyers_saw_sold_out');
const gaveUp = new Counter('buyers_gave_up_waiting');
const busy = new Counter('server_busy');                // 503 anywhere: overload
const limited = new Counter('rate_limited');            // 429 anywhere
const unexpected = new Counter('unexpected_responses'); // anything else: a real problem

export const options = {
  scenarios: {
    sale: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      // Buyers wait in line, so many are in flight at once.
      preAllocatedVUs: Math.min(RATE * 10, 2000),
      maxVUs: 5000,
    },
  },
  // p(99) included so the results script can read tail latency from --summary-export.
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    unexpected_responses: ['count==0'],
    // Always-passing thresholds: they make k6 report these per-endpoint latencies separately.
    'http_req_duration{name:hold}': ['p(99)<60000'],
    'http_req_duration{name:checkout}': ['p(99)<60000'],
    'http_req_duration{name:event summary}': ['p(99)<60000'],
  },
};

const JSON_HEADERS = { 'Content-Type': 'application/json' };

export function setup() {
  const seatsPerRow = Math.min(SEATS, 200);
  const rows = Math.ceil(SEATS / seatsPerRow);
  const created = http.post(`${BASE_URL}/api/events`, JSON.stringify({
    name: `k6 flash sale (waiting room ${WAITING_ROOM ? 'on' : 'off'}) ${new Date().toISOString()}`,
    startsAt: '2027-06-01T00:00:00Z',
    sections: [{ name: 'GA', rows, seatsPerRow }],
  }), { headers: JSON_HEADERS });
  check(created, { 'event created': (r) => r.status === 201 });
  const eventId = created.json('id');

  if (WAITING_ROOM) {
    const room = http.put(`${BASE_URL}/api/events/${eventId}/waiting-room`, JSON.stringify({
      admitPerTick: ADMIT_PER_TICK, maxActive: MAX_ACTIVE, passTtlSeconds: 300,
    }), { headers: JSON_HEADERS });
    check(room, { 'waiting room enabled': (r) => r.status === 200 });
  }

  const seats = http.get(`${BASE_URL}/api/events/${eventId}/seats?limit=1000`).json();
  return { eventId, seatIds: seats.map((s) => s.id).slice(0, SEATS) };
}

export default function (data) {
  const holder = `buyer-${__VU}-${__ITER}`;
  // One client id per buyer, so the per-client rate limit applies to each buyer separately.
  const headers = { ...JSON_HEADERS, 'X-Client-Id': holder };

  let ticket = null;
  if (WAITING_ROOM) {
    ticket = waitInLine(data.eventId, holder, headers);
    if (ticket === null) return;
    headers['X-Queue-Ticket'] = ticket;
  }

  // Cached in Redis, so thousands of buyers checking this doesn't touch Postgres.
  const summary = http.get(`${BASE_URL}/api/events/${data.eventId}`, { tags: { name: 'event summary' } });
  if (summary.status === 200 && summary.json('available') === 0) {
    soldOut.add(1);
    leave(data.eventId, ticket);
    return;
  }

  // Try a few random seats: in a rush, the first one you pick is often already gone.
  for (let attempt = 0; attempt < 5; attempt++) {
    const seatId = data.seatIds[Math.floor(Math.random() * data.seatIds.length)];
    const hold = http.post(`${BASE_URL}/api/seats/${seatId}/hold`,
      JSON.stringify({ holderId: holder }), { headers, tags: { name: 'hold' } });

    if (hold.status === 409) { lostRace.add(1); continue; }
    if (!record(hold, 201)) break;

    const checkout = http.post(`${BASE_URL}/api/checkout`,
      JSON.stringify({ seatId, holderId: holder }),
      // One key per purchase attempt; a retry of this same request would reuse it.
      { headers: { ...headers, 'Idempotency-Key': `${holder}-seat-${seatId}` }, tags: { name: 'checkout' } });
    if (checkout.status === 201) purchased.add(1);
    else if (checkout.status === 202) pending.add(1);
    else if (checkout.status === 402) declined.add(1);
    else record(checkout, 201);
    break;
  }
  // Free the slot so the next person in line can be admitted.
  leave(data.eventId, ticket);
}

function waitInLine(eventId, holder, headers) {
  const started = Date.now();
  const joined = http.post(`${BASE_URL}/api/events/${eventId}/queue`,
    JSON.stringify({ holderId: holder }), { headers, tags: { name: 'join queue' } });
  if (joined.status !== 202 && joined.status !== 200) { record(joined, 202); return null; }
  const ticket = joined.json('ticket');
  let state = joined.json('state');

  while (state === 'WAITING') {
    if ((Date.now() - started) / 1000 > MAX_WAIT) { gaveUp.add(1); leave(eventId, ticket); return null; }
    sleep(1);
    const status = http.get(`${BASE_URL}/api/events/${eventId}/queue/${ticket}`, { tags: { name: 'queue status' } });
    if (!record(status, 200)) return null;
    state = status.json('state');
  }
  queueWait.add((Date.now() - started) / 1000);
  return state === 'ADMITTED' ? ticket : null;
}

function leave(eventId, ticket) {
  if (ticket) {
    http.del(`${BASE_URL}/api/events/${eventId}/queue/${ticket}`, null, { tags: { name: 'leave queue' } });
  }
}

/** Counts overload and rate-limit responses; returns true if the status was the expected one. */
function record(res, expected) {
  if (res.status === expected) return true;
  if (res.status === 503) busy.add(1);
  else if (res.status === 429) limited.add(1);
  else unexpected.add(1, { status: String(res.status), name: res.request ? res.request.url : '' });
  return false;
}

export function teardown(data) {
  sleep(3); // let the 2-second availability cache expire, so the counts below are fresh
  const summary = http.get(`${BASE_URL}/api/events/${data.eventId}`).json();
  console.log(`Event ${data.eventId} at the end: ${JSON.stringify(summary)}`);
  console.log('Check: "sold" must equal purchases_confirmed (plus any pending ones that later succeeded).');
  console.log('       If sold is ever higher than the seats for sale, a seat was double-booked.');
}
