import { useCallback, useEffect, useState } from 'react'
import { api, explain, type Order, type Seat } from '../api'
import { log } from '../log'
import { usePolling } from '../usePolling'

type Phase = 'enter' | 'waiting' | 'shopping' | 'held' | 'paying' | 'done'

type Props = {
  eventId: number
  selectedSeat: Seat | null
  onMySeatChange: (seatId: number | null) => void
}

function useNow(): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const handle = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(handle)
  }, [])
  return now
}

function formatSeconds(total: number): string {
  const s = Math.max(0, Math.round(total))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}

/**
 * One buyer's journey: waiting room -> hold a seat -> pay.
 * Open two browser tabs with different names to watch two buyers race for one seat.
 */
export function BuyerPanel({ eventId, selectedSeat, onMySeatChange }: Props) {
  const now = useNow()
  const [phase, setPhase] = useState<Phase>('enter')
  const [name, setName] = useState('')
  const [ticket, setTicket] = useState<string | null>(null)
  const [position, setPosition] = useState<number | null>(null)
  const [passExpiresAt, setPassExpiresAt] = useState<number | null>(null)
  const [heldSeatId, setHeldSeatId] = useState<number | null>(null)
  const [holdExpiresAt, setHoldExpiresAt] = useState<number | null>(null)
  const [idempotencyKey, setIdempotencyKey] = useState('')
  const [order, setOrder] = useState<Order | null>(null)
  const [message, setMessage] = useState('')

  async function enter() {
    const res = await api.join(eventId, name)
    log('POST /queue', res.status, res.ok ? `${res.body.state}${res.body.position ? `, position ${res.body.position}` : ''}` : explain(res.status, res.body))
    if (!res.ok) return setMessage(explain(res.status, res.body))
    setMessage('')
    setTicket(res.body.ticket)
    applyQueueState(res.body.state, res.body.position, res.body.passExpiresInSeconds)
  }

  function applyQueueState(state: string, pos: number | null, passSeconds: number | null) {
    if (state === 'WAITING') {
      setPosition(pos)
      setPhase('waiting')
    } else if (state === 'ADMITTED') {
      setPassExpiresAt(passSeconds ? Date.now() + passSeconds * 1000 : null)
      setPhase((p) => (p === 'waiting' || p === 'enter' ? 'shopping' : p))
    } else if (state === 'NOT_REQUIRED') {
      setPassExpiresAt(null)
      setPhase((p) => (p === 'enter' ? 'shopping' : p))
    } else {
      setMessage('Your place in line expired. Join again.')
      setPhase('enter')
    }
  }

  // While waiting, ask the server for our position once a second.
  const pollQueue = useCallback(async () => {
    if (!ticket) return
    const res = await api.ticket(eventId, ticket)
    if (res.ok) applyQueueState(res.body.state, res.body.position, res.body.passExpiresInSeconds)
  }, [eventId, ticket])
  usePolling(pollQueue, 1000, phase === 'waiting')

  async function hold() {
    if (!selectedSeat) return
    const res = await api.hold(selectedSeat.id, name, ticket)
    log(`POST /seats/${selectedSeat.id}/hold`, res.status,
      res.ok ? `held until ${new Date(res.body.expiresAt).toLocaleTimeString()}` : explain(res.status, res.body))
    if (!res.ok) return setMessage(explain(res.status, res.body))
    setMessage('')
    setHeldSeatId(selectedSeat.id)
    setHoldExpiresAt(new Date(res.body.expiresAt).getTime())
    // One idempotency key per purchase. Retrying the payment reuses it, so you can't be charged twice.
    setIdempotencyKey(crypto.randomUUID())
    onMySeatChange(selectedSeat.id)
    setPhase('held')
  }

  async function release() {
    if (heldSeatId === null) return
    const res = await api.release(heldSeatId, name)
    log(`DELETE /seats/${heldSeatId}/hold`, res.status)
    setHeldSeatId(null)
    onMySeatChange(null)
    setPhase('shopping')
  }

  async function pay() {
    if (heldSeatId === null) return
    const res = await api.checkout(heldSeatId, name, idempotencyKey)
    const replayed = res.headers.get('Idempotent-Replayed') === 'true'
    log('POST /checkout', res.status,
      `${res.body.status ?? res.body.error ?? ''}${replayed ? ' (replayed: same key, no second charge)' : ''}`)
    if (res.body.orderId) setOrder(res.body)
    if (res.status === 201) {
      setMessage(replayed ? 'Same idempotency key: the server returned the original result instead of charging again.' : '')
      setPhase('done')
    } else if (res.status === 202) {
      setMessage('The payment provider timed out. The charge may or may not have happened, so the order waits for a webhook or reconciliation.')
      setPhase('paying')
    } else if (res.status === 402) {
      setMessage(`Payment declined (${res.body.failureReason ?? 'card declined'}). The mock provider declines about 10% of cards.`)
      setPhase('done')
    } else {
      setMessage(explain(res.status, res.body))
    }
  }

  // After a 202, poll the order until a webhook or the reconciler settles it.
  const pollOrder = useCallback(async () => {
    if (!order) return
    const res = await api.order(order.orderId)
    if (!res.ok) return
    setOrder(res.body)
    if (res.body.status !== 'PENDING_PAYMENT') {
      log(`GET /orders/${order.orderId}`, res.status, `settled: ${res.body.status}`)
      setMessage(res.body.status === 'CONFIRMED' ? 'The webhook arrived: payment confirmed.' : `Settled as ${res.body.status}.`)
      setPhase('done')
    }
  }, [order])
  usePolling(pollOrder, 1000, phase === 'paying')

  function buyAnother() {
    setHeldSeatId(null)
    setOrder(null)
    setMessage('')
    onMySeatChange(null)
    setPhase('shopping')
  }

  return (
    <section className="panel">
      <h2>Buyer</h2>

      {phase === 'enter' && (
        <div className="field-row">
          <label>Your name <input value={name} onChange={(e) => setName(e.target.value.trim())} placeholder="e.g. alice" /></label>
          <button disabled={!name} onClick={enter}>Enter the sale</button>
        </div>
      )}

      {phase === 'waiting' && (
        <div className="callout">
          <div className="big">#{position ?? '…'}</div>
          <p>You're in line. Buyers are admitted in small batches so the database isn't overwhelmed.</p>
        </div>
      )}

      {phase === 'shopping' && (
        <>
          {passExpiresAt && <p className="hint">Admitted. Your pass expires in {formatSeconds((passExpiresAt - now) / 1000)}.</p>}
          <p>{selectedSeat ? `Selected seat #${selectedSeat.id} (${selectedSeat.rowLabel}-${selectedSeat.seatNumber}).` : 'Pick a seat on the map.'}</p>
          <button disabled={!selectedSeat || selectedSeat.status !== 'AVAILABLE'} onClick={hold}>Hold this seat</button>
          {selectedSeat && selectedSeat.status !== 'AVAILABLE' &&
            <p className="hint">That seat looks taken. You can still try: the server, not this map, decides. <button className="link" onClick={hold}>Try anyway</button></p>}
        </>
      )}

      {phase === 'held' && holdExpiresAt && (
        <>
          <p>Seat #{heldSeatId} is yours for <strong>{formatSeconds((holdExpiresAt - now) / 1000)}</strong>.</p>
          <p className="hint">Idempotency key for this purchase: <code>{idempotencyKey.slice(0, 8)}…</code></p>
          <div className="field-row">
            <button onClick={pay}>Pay</button>
            <button className="secondary" onClick={release}>Release seat</button>
          </div>
        </>
      )}

      {phase === 'paying' && <div className="callout"><p>Waiting for the payment outcome… (order #{order?.orderId})</p></div>}

      {phase === 'done' && order && (
        <>
          <div className={`callout ${order.status === 'CONFIRMED' ? 'success' : 'failure'}`}>
            <p>Order #{order.orderId}: <strong>{order.status}</strong> for seat #{order.seatId}</p>
          </div>
          <div className="field-row">
            {order.status === 'CONFIRMED' && <button className="secondary" onClick={pay}>Pay again with the same key</button>}
            <button onClick={buyAnother}>Buy another seat</button>
          </div>
        </>
      )}

      {message && <p className={phase === 'done' && order?.status === 'CONFIRMED' ? 'hint' : 'error'}>{message}</p>}
    </section>
  )
}
