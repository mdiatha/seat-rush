// A tiny shared log of API calls, so the UI can show what the backend actually answered.
export type LogEntry = { id: number; at: Date; label: string; status: number; detail: string }

type Listener = (entries: LogEntry[]) => void

let entries: LogEntry[] = []
let nextId = 1
const listeners = new Set<Listener>()

export function log(label: string, status: number, detail = '') {
  entries = [{ id: nextId++, at: new Date(), label, status, detail }, ...entries].slice(0, 60)
  listeners.forEach((l) => l(entries))
}

export function subscribe(listener: Listener): () => void {
  listeners.add(listener)
  listener(entries)
  return () => listeners.delete(listener)
}
