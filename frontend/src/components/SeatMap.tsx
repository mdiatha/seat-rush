import { useCallback, useState } from 'react'
import { api, type EventSummary, type Seat } from '../api'
import { usePolling } from '../usePolling'

type Props = {
  eventId: number
  selectedSeatId: number | null
  mySeatId: number | null
  onSelect: (seat: Seat) => void
}

/**
 * Live seat map. Seats are re-read every 2 s, so you see other buyers (another tab, or a
 * k6 load test) grabbing seats. The counts on top come from the Redis-cached summary and
 * can lag a couple of seconds behind the map: that's the cache's allowed staleness.
 */
export function SeatMap({ eventId, selectedSeatId, mySeatId, onSelect }: Props) {
  const [seats, setSeats] = useState<Seat[]>([])
  const [summary, setSummary] = useState<EventSummary | null>(null)
  const [error, setError] = useState('')

  const refresh = useCallback(async () => {
    const [seatRes, summaryRes] = await Promise.all([api.seats(eventId), api.event(eventId)])
    if (seatRes.ok) {
      setSeats(seatRes.body)
      setError('')
    } else {
      setError(`Could not load seats (HTTP ${seatRes.status}). Is the backend running?`)
    }
    if (summaryRes.ok) setSummary(summaryRes.body)
  }, [eventId])

  usePolling(refresh, 2000)

  const rows = new Map<string, Seat[]>()
  for (const seat of seats) {
    const key = `${seat.section} ${seat.rowLabel}`
    rows.set(key, [...(rows.get(key) ?? []), seat])
  }

  return (
    <section className="panel">
      <h2>{summary?.name ?? `Event #${eventId}`}</h2>
      {summary && (
        <div className="stats">
          <span className="stat available">{summary.available} available</span>
          <span className="stat held">{summary.held} held</span>
          <span className="stat sold">{summary.sold} sold</span>
          <span className="hint">(counts cached in Redis for 2 s)</span>
        </div>
      )}
      {error && <p className="error">{error}</p>}
      <div className="stage">STAGE</div>
      <div className="seat-map">
        {[...rows.entries()].map(([row, rowSeats]) => (
          <div className="seat-row" key={row}>
            <span className="row-label">{rowSeats[0].rowLabel}</span>
            {rowSeats.map((seat) => {
              const mine = seat.id === mySeatId
              const classes = ['seat', seat.status.toLowerCase(),
                mine ? 'mine' : '', seat.id === selectedSeatId ? 'selected' : ''].join(' ')
              return (
                <button key={seat.id} className={classes} title={`${row} seat ${seat.seatNumber} (#${seat.id}): ${seat.status}`}
                  onClick={() => onSelect(seat)}>
                  {seat.seatNumber}
                </button>
              )
            })}
          </div>
        ))}
      </div>
      <div className="legend">
        <span className="seat available" /> available <span className="seat held" /> held
        <span className="seat sold" /> sold <span className="seat mine" /> yours
      </div>
    </section>
  )
}
