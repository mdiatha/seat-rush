import { useCallback, useState } from 'react'
import type { Seat } from './api'
import { ApiLog } from './components/ApiLog'
import { BuyerPanel } from './components/BuyerPanel'
import { OperatorPanel } from './components/OperatorPanel'
import { SeatMap } from './components/SeatMap'

export default function App() {
  const [eventId, setEventId] = useState<number | null>(null)
  const [selectedSeat, setSelectedSeat] = useState<Seat | null>(null)
  const [mySeatId, setMySeatId] = useState<number | null>(null)

  const changeEvent = useCallback((id: number) => {
    setEventId(id)
    setSelectedSeat(null)
    setMySeatId(null)
  }, [])

  return (
    <div className="app">
      <header>
        <h1>Seat Rush</h1>
        <p>Flash-sale ticketing.</p>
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
