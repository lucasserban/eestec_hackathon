import { useCallback, useEffect, useRef, useState } from 'react'
import { api, errorMessage, getToken } from './api'

/**
 * Polls an endpoint. Keeps the previous data while refetching (no skeleton
 * flash); `stale` lets the view dim instead of blanking.
 */
export function usePoll<T>(path: string | null, intervalMs: number, deps: unknown[] = []) {
  const [data, setData] = useState<T | undefined>(undefined)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const pathRef = useRef(path)
  pathRef.current = path

  const refresh = useCallback(async () => {
    const p = pathRef.current
    if (!p) return
    setLoading(true)
    try {
      const d = await api<T>(p)
      if (pathRef.current === p) {
        setData(d)
        setError(null)
      }
    } catch (e) {
      if ((e as Error).name !== 'AbortError') setError(errorMessage(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (!path) return
    refresh()
    if (intervalMs <= 0) return
    const id = window.setInterval(() => {
      if (!document.hidden) refresh()
    }, intervalMs)
    return () => window.clearInterval(id)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path, intervalMs, ...deps])

  return { data, error, loading, refresh, setData }
}

/**
 * Live "alerts changed" push (Server-Sent Events). EventSource cannot send the
 * Authorization header, so the stream is read with fetch. Reconnects with a
 * short back-off; polling elsewhere stays as the safety net.
 */
export function useAlertStream(onChange: () => void) {
  const cb = useRef(onChange)
  cb.current = onChange
  useEffect(() => {
    let stopped = false
    let ctrl: AbortController | null = null
    let retry = 1000
    const run = async () => {
      while (!stopped) {
        ctrl = new AbortController()
        try {
          const res = await fetch('/api/v1/alerts/stream', {
            headers: { Accept: 'text/event-stream', Authorization: `Bearer ${getToken() ?? ''}` },
            signal: ctrl.signal,
          })
          if (!res.ok || !res.body) throw new Error(`stream HTTP ${res.status}`)
          retry = 1000
          const reader = res.body.getReader()
          const dec = new TextDecoder()
          let buf = ''
          while (!stopped) {
            const { done, value } = await reader.read()
            if (done) break
            buf += dec.decode(value, { stream: true })
            let i: number
            while ((i = buf.indexOf('\n\n')) >= 0) {
              const block = buf.slice(0, i)
              buf = buf.slice(i + 2)
              if (/^event: ?alerts/m.test(block)) cb.current()
            }
          }
        } catch {
          /* network drop or abort: retry below */
        }
        if (stopped) return
        await new Promise((r) => window.setTimeout(r, retry))
        retry = Math.min(retry * 2, 15000)
      }
    }
    void run()
    return () => {
      stopped = true
      ctrl?.abort()
    }
  }, [])
}

export function useLocalState<T>(key: string, initial: T): [T, (v: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const raw = localStorage.getItem(key)
      return raw ? (JSON.parse(raw) as T) : initial
    } catch {
      return initial
    }
  })
  const set = useCallback(
    (v: T) => {
      setValue(v)
      try {
        localStorage.setItem(key, JSON.stringify(v))
      } catch {
        /* ignore */
      }
    },
    [key],
  )
  return [value, set]
}
