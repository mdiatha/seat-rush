import { useEffect, useState } from 'react'
import { subscribe, type LogEntry } from '../log'

function statusClass(status: number): string {
  if (status < 300) return 'ok'
  if (status === 429 || status === 503) return 'busy'
  return 'warn'
}

/** Every request this tab made and what the server answered: the backend's behaviour, made visible. */
export function ApiLog() {
  const [entries, setEntries] = useState<LogEntry[]>([])
  useEffect(() => subscribe(setEntries), [])

  return (
    <section className="panel log">
      <h2>What the server said</h2>
      {entries.length === 0 && <p className="hint">Requests appear here as you use the app.</p>}
      <ul>
        {entries.map((e) => (
          <li key={e.id}>
            <span className="time">{e.at.toLocaleTimeString()}</span>
            <span className={`code ${statusClass(e.status)}`}>{e.status}</span>
            <span className="label">{e.label}</span>
            <span className="detail">{e.detail}</span>
          </li>
        ))}
      </ul>
    </section>
  )
}
