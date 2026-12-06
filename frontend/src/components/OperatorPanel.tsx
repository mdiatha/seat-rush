import { useState } from 'react'
import { api, explain } from '../api'
import { log } from '../log'

type Props = {
  eventId: number | null
  onEventChange: (id: number) => void
}

/** The "box office" side: create an event and switch its waiting room on or off. */
export function OperatorPanel({ eventId, onEventChange }: Props) {
  const [rows, setRows] = useState(8)
  const [seatsPerRow, setSeatsPerRow] = useState(12)
  const [admitPerTick, setAdmitPerTick] = useState(2)
  const [maxActive, setMaxActive] = useState(5)
  const [loadId, setLoadId] = useState('')
  const [message, setMessage] = useState('')

  async function create() {
    const res = await api.createEvent(`Demo sale ${new Date().toLocaleTimeString()}`, rows, seatsPerRow)
    log('POST /api/events', res.status, res.ok ? `event ${res.body.id}, ${res.body.totalSeats} seats` : explain(res.status, res.body))
    if (res.ok) onEventChange(res.body.id)
  }

  async function enable() {
    if (eventId === null) return
    const res = await api.enableWaitingRoom(eventId, admitPerTick, maxActive, 300)
    log('PUT /waiting-room', res.status, res.ok ? `admit ${admitPerTick}/s, max ${maxActive} shopping` : explain(res.status, res.body))
    setMessage(res.ok ? 'Waiting room ON: buyers must queue before holding a seat.' : explain(res.status, res.body))
  }

  async function disable() {
    if (eventId === null) return
    const res = await api.disableWaitingRoom(eventId)
    log('DELETE /waiting-room', res.status)
    setMessage(res.ok ? 'Waiting room OFF: anyone can hold a seat directly.' : explain(res.status, res.body))
  }

  return (
    <section className="panel">
      <h2>Box office</h2>
      <div className="field-row">
        <label>Rows <input type="number" min={1} max={30} value={rows} onChange={(e) => setRows(+e.target.value)} /></label>
        <label>Seats per row <input type="number" min={1} max={30} value={seatsPerRow} onChange={(e) => setSeatsPerRow(+e.target.value)} /></label>
        <button onClick={create}>Create event</button>
      </div>
      <div className="field-row">
        <label>Open event # <input value={loadId} onChange={(e) => setLoadId(e.target.value)} placeholder="id" /></label>
        <button className="secondary" disabled={!/^\d+$/.test(loadId)} onClick={() => onEventChange(Number(loadId))}>Open</button>
      </div>
      {eventId !== null && (
        <>
          <h3>Waiting room for event #{eventId}</h3>
          <div className="field-row">
            <label>Admit per second <input type="number" min={1} value={admitPerTick} onChange={(e) => setAdmitPerTick(+e.target.value)} /></label>
            <label>Max shopping at once <input type="number" min={1} value={maxActive} onChange={(e) => setMaxActive(+e.target.value)} /></label>
          </div>
          <div className="field-row">
            <button onClick={enable}>Turn on</button>
            <button className="secondary" onClick={disable}>Turn off</button>
          </div>
          {message && <p className="hint">{message}</p>}
        </>
      )}
    </section>
  )
}
