import { useEffect, useState } from 'react'
import { api, errorMessage } from '../api'
import type { TraceDto } from '../types'
import { ms } from '../format'
import { Badge, ErrorNote, Spinner, cx } from './ui'

const STEP_HINT: Record<string, string> = {
  RECEIVED: 'Request reached a filegrid-api replica (via the TLS gateway)',
  IDEMPOTENCY_CHECK: 'Idempotency ledger claim (zero duplication)',
  QUEUED: 'Waited in the category bulkhead queue',
  POLICY_RESOLVED: 'Routing policy loaded from the live policy table',
  ENCRYPTING: 'AES-256-GCM CPU time (streamed inline with the storage write)',
  STORAGE_WRITE: 'Bytes streamed to the storage backend',
  STORAGE_SKIPPED: 'Backend skipped (circuit open / simulated outage)',
  FAILOVER: 'Primary failed → written to fallback storage',
  METADATA_COMMITTED: 'Metadata + hashes committed in one transaction',
  REQUEST_COMPLETED: 'Total request time',
  CHUNK_RECEIVED: 'Resumable chunk spooled + checksum verified',
  ASSEMBLING: 'Chunks streamed in order through the ingest pipeline',
  INTEGRITY_VERIFY: 'Re-hash of stored bytes vs upload-time SHA-256',
  STORAGE_READ: 'Bytes streamed back from storage',
  INTEGRITY_VERIFIED: 'Download hash matched before the last block was released',
  TAMPERED_IN_STORAGE: 'Chaos: a byte was flipped directly in storage',
}

function statusColor(s: string) {
  return s === 'ERROR' ? 'var(--color-crit)' : s === 'WARN' ? 'var(--color-warn)' : 'var(--color-accent)'
}

export function TraceTimeline({ traceId }: { traceId: string }) {
  const [trace, setTrace] = useState<TraceDto | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [open, setOpen] = useState<number | null>(null)

  useEffect(() => {
    let cancelled = false
    setTrace(null)
    setError(null)
    // Spans are flushed every 500 ms; retry briefly for a trace that just happened.
    const load = async (attempt: number) => {
      try {
        const t = await api<TraceDto>(`/api/v1/traces/${encodeURIComponent(traceId)}`)
        if (!cancelled) setTrace(t)
      } catch (e) {
        if (cancelled) return
        if (attempt < 4) setTimeout(() => load(attempt + 1), 700)
        else setError(errorMessage(e))
      }
    }
    void load(0)
    return () => {
      cancelled = true
    }
  }, [traceId])

  if (error) return <ErrorNote>{error}</ErrorNote>
  if (!trace) return <div className="flex items-center gap-2 text-xs text-ink-3"><Spinner /> Loading trace…</div>
  const total = Math.max(trace.totalMs, 0.001)
  const instances = [...new Set(trace.spans.map((s) => s.instance).filter(Boolean))]

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2 text-xs text-ink-2">
        <span className="font-mono text-ink">{trace.traceId}</span>
        <Badge>{trace.spans.length} steps</Badge>
        <Badge>total {ms(trace.totalMs)}</Badge>
        {instances.map((i) => <Badge key={i} tone="accent">replica {i}</Badge>)}
        {trace.spans.some((s) => s.status === 'ERROR') && <Badge tone="crit" icon="alert">has errors</Badge>}
      </div>
      <ol className="space-y-1">
        {trace.spans.map((s, i) => {
          const left = (s.offsetMs / total) * 100
          const width = Math.max(0.6, (s.durationMs / total) * 100)
          const isOpen = open === i
          return (
            <li key={i} className="rounded-md hover:bg-card-2">
              <button type="button" className="grid w-full grid-cols-[minmax(130px,190px)_1fr_70px] items-center gap-3 px-2 py-1.5 text-left"
                      onClick={() => setOpen(isOpen ? null : i)} aria-expanded={isOpen}>
                <span className="truncate text-xs font-medium text-ink" title={STEP_HINT[s.step]}>{s.step}</span>
                <span className="relative h-3 rounded bg-page">
                  <span className="absolute top-0 h-3 rounded" style={{ left: `${Math.min(left, 99.4)}%`, width: `${Math.min(width, 100 - Math.min(left, 99.4))}%`, background: statusColor(s.status) }} />
                </span>
                <span className="num text-right text-[11px] text-ink-2">{s.durationMs > 0 ? ms(s.durationMs) : `+${ms(s.offsetMs)}`}</span>
              </button>
              {isOpen && (
                <div className="mx-2 mb-2 rounded border border-line bg-page p-2">
                  {STEP_HINT[s.step] && <p className="mb-1.5 text-[11px] text-ink-3">{STEP_HINT[s.step]}</p>}
                  <pre className={cx('overflow-x-auto whitespace-pre-wrap break-all font-mono text-[11px]', s.status === 'ERROR' ? 'text-[#ffb3b3]' : 'text-ink-2')}>
                    {JSON.stringify({ status: s.status, startedAt: s.startedAt, offsetMs: Number(s.offsetMs.toFixed(3)), instance: s.instance, ...s.attributes }, null, 2)}
                  </pre>
                </div>
              )}
            </li>
          )
        })}
      </ol>
    </div>
  )
}
