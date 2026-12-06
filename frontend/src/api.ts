// Typed wrappers around the Seat Rush REST API.
// Every call returns the HTTP status too: in this app, 409/402/403/429/503 are normal
// outcomes the UI explains, not exceptions.

export type EventSummary = {
  id: number
  name: string
  startsAt: string
  totalSeats: number
  available: number
  held: number
  sold: number
}

export type SeatStatus = 'AVAILABLE' | 'HELD' | 'SOLD'

export type Seat = {
  id: number
  section: string
  rowLabel: string
  seatNumber: number
  status: SeatStatus
}

export type QueueState = 'NOT_REQUIRED' | 'WAITING' | 'ADMITTED' | 'EXPIRED'

export type TicketStatus = {
  ticket: string | null
  state: QueueState
  position: number | null
  passExpiresInSeconds: number | null
}

export type Hold = {
  seatId: number
  holderId: string
  expiresAt: string
  strategy: string
  attempts: number
}

export type Order = {
  orderId: number
  seatId: number
  holderId: string
  status: 'PENDING_PAYMENT' | 'CONFIRMED' | 'FAILED' | 'REFUND_REQUIRED' | 'REFUNDED'
  amountCents: number
  chargeId: string | null
  failureReason: string | null
}

export type ApiError = { error?: string; message?: string; retryAfterMs?: number }

export type Response<T> = {
  status: number
  ok: boolean
  body: T & ApiError
  headers: Headers
}

// In dev, Vite proxies /api to localhost:8080 (see vite.config.ts). In a production
// build there's no proxy, so VITE_API_BASE_URL points straight at the deployed API.
const API_BASE = import.meta.env.VITE_API_BASE_URL ?? ''

async function call<T>(method: string, path: string, body?: unknown, headers: Record<string, string> = {}): Promise<Response<T>> {
  const res = await fetch(`${API_BASE}${path}`, {
    method,
    headers: body === undefined ? headers : { 'Content-Type': 'application/json', ...headers },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const text = await res.text()
  let parsed: unknown = {}
  try {
    parsed = text ? JSON.parse(text) : {}
  } catch {
    parsed = { error: `HTTP_${res.status}`, message: text }
  }
  return { status: res.status, ok: res.ok, body: parsed as T & ApiError, headers: res.headers }
}

/** One id per browser tab: used as the buyer's rate-limit identity. */
const clientId = `web-${crypto.randomUUID()}`

export const api = {
  createEvent: (name: string, rows: number, seatsPerRow: number) =>
    call<EventSummary>('POST', '/api/events', {
      name,
      startsAt: new Date(Date.now() + 30 * 86_400_000).toISOString(),
      sections: [{ name: 'Floor', rows, seatsPerRow }],
    }),

  event: (id: number) => call<EventSummary>('GET', `/api/events/${id}`),

  seats: (id: number) => call<Seat[]>('GET', `/api/events/${id}/seats?limit=1000`),

  enableWaitingRoom: (id: number, admitPerTick: number, maxActive: number, passTtlSeconds: number) =>
    call('PUT', `/api/events/${id}/waiting-room`, { admitPerTick, maxActive, passTtlSeconds }),

  disableWaitingRoom: (id: number) => call('DELETE', `/api/events/${id}/waiting-room`),

  join: (id: number, holderId: string) =>
    call<TicketStatus>('POST', `/api/events/${id}/queue`, { holderId }, { 'X-Client-Id': clientId }),

  ticket: (id: number, ticket: string) => call<TicketStatus>('GET', `/api/events/${id}/queue/${ticket}`),

  leave: (id: number, ticket: string) => call('DELETE', `/api/events/${id}/queue/${ticket}`),

  hold: (seatId: number, holderId: string, ticket: string | null) =>
    call<Hold>('POST', `/api/seats/${seatId}/hold?strategy=atomic`, { holderId }, {
      'X-Client-Id': clientId,
      ...(ticket ? { 'X-Queue-Ticket': ticket } : {}),
    }),

  release: (seatId: number, holderId: string) =>
    call('DELETE', `/api/seats/${seatId}/hold?holderId=${encodeURIComponent(holderId)}`),

  checkout: (seatId: number, holderId: string, idempotencyKey: string) =>
    call<Order>('POST', '/api/checkout', { seatId, holderId }, {
      'X-Client-Id': clientId,
      'Idempotency-Key': idempotencyKey,
    }),

  order: (orderId: number) => call<Order>('GET', `/api/orders/${orderId}`),
}

/** A short, human explanation for the non-2xx responses the API is designed to return. */
export function explain(status: number, body: ApiError): string {
  switch (body.error) {
    case 'SEAT_UNAVAILABLE': return 'Someone else got that seat first. Pick another one.'
    case 'NOT_ADMITTED_FROM_WAITING_ROOM': return 'You need to be admitted from the waiting room before holding a seat.'
    case 'RATE_LIMITED': return `Slow down: too many requests. Try again in ${Math.ceil((body.retryAfterMs ?? 1000) / 1000)}s.`
    case 'HOLD_NOT_VALID': return 'Your hold expired. Hold the seat again.'
    case 'SEAT_PAYMENT_IN_PROGRESS': return 'Another buyer is paying for this seat right now.'
    case 'IDEMPOTENCY_KEY_IN_PROGRESS': return 'This payment is still being processed. Wait a moment.'
  }
  if (status === 503) return 'The system is overloaded right now (this is what the waiting room prevents). Try again.'
  return body.message ?? body.error ?? `Unexpected response (HTTP ${status}).`
}
