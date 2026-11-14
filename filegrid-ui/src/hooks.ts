import { useCallback, useEffect, useRef, useState } from 'react'
import { api, errorMessage } from './api'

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
