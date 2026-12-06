import { useEffect, useRef } from 'react'

/** Calls fn every intervalMs while enabled (and once immediately). */
export function usePolling(fn: () => void | Promise<void>, intervalMs: number, enabled = true) {
  const saved = useRef(fn)
  useEffect(() => {
    saved.current = fn
  }, [fn])

  useEffect(() => {
    if (!enabled) return
    let cancelled = false
    const tick = async () => {
      if (!cancelled) await saved.current()
    }
    void tick()
    const handle = setInterval(tick, intervalMs)
    return () => {
      cancelled = true
      clearInterval(handle)
    }
  }, [intervalMs, enabled])
}
