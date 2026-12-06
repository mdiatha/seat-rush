import { useCallback, useState } from 'react'
import type { Seat } from './api'
import { ApiLog } from './components/ApiLog'
import { BuyerPanel } from './components/BuyerPanel'
import { OperatorPanel } from './components/OperatorPanel'
import { SeatMap } from './components/SeatMap'

function eventFromUrl(): number | null {
  const value = new URLSearchParams(window.location.search).get('event')
  return value && /^\d+$/.test(value) ? Number(value) : null
}

export default function App() {
  const [eventId, setEventId] = useState<number | null>(eventFromUrl)
  const [selectedSeat, setSelectedSeat] = useState<Seat | null>(null)
  const [mySeatId, setMySeatId] = useState<number | null>(null)

  const changeEvent = useCallback((id: number) => {
    setEventId(id)
    setSelectedSeat(null)
    setMySeatId(null)
    // Keep the event in the URL so a second tab can open the same sale.
    window.history.replaceState(null, '', `?event=${id}`)
  }, [])

  return (
    <div className="app">
      <header>
        <h1>Seat Rush</h1>
        <p>Flash-sale ticketing. Open this page in two tabs and race yourself for the same seat.</p>
      </header>
      <main>
        <div className="column">
          <OperatorPanel eventId={eventId} onEventChange={changeEvent} />
          {/* key: switching events remounts the panel, so each sale starts a fresh journey */}
          {eventId !== null && <BuyerPanel key={eventId} eventId={eventId} selectedSeat={selectedSeat} onMySeatChange={setMySeatId} />}
        </div>
        <div className="column wide">
          {eventId !== null
            ? <SeatMap eventId={eventId} selectedSeatId={selectedSeat?.id ?? null} mySeatId={mySeatId} onSelect={setSelectedSeat} />
            : <section className="panel"><p>Create an event in the box office to start a sale.</p></section>}
          <ApiLog />
        </div>
      </main>
    </div>
  )
}
