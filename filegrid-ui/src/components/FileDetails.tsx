import { useEffect, useState } from 'react'
import { api, ApiError, errorMessage } from '../api'
import type { AuditEntry, FileView, VerificationResult } from '../types'
import { bytes, dateTime, ms, shortHash } from '../format'
import { Badge, Button, CategoryTag, ErrorNote, Hash, KV, StorageTag } from './ui'
import { TraceTimeline } from './TraceTimeline'

const PRE_VERIFY_MAX = 64 * 1024 * 1024

/**
 * Small/medium files: fetched and checked first, so an integrity failure shows a
 * proper explanation. Large files: native streaming download via a short-lived
 * ticket URL (the server verifies while streaming and aborts on mismatch).
 */
export async function downloadFile(f: FileView): Promise<void> {
  const t = await api<{ url: string }>(`/api/v1/files/${f.id}/download-ticket`, { method: 'POST' })
  if (f.sizeBytes > PRE_VERIFY_MAX) {
    const a = document.createElement('a')
    a.href = t.url
    a.rel = 'noopener'
    document.body.appendChild(a)
    a.click()
    a.remove()
    return
  }
  const res = await fetch(t.url) // the scoped ticket travels as ?access_token=
  if (!res.ok) {
    let p: { detail?: string; code?: string; details?: Record<string, unknown> } = {}
    try {
      p = await res.json()
    } catch {
      /* ignore */
    }
    throw new ApiError(res.status, p.detail ?? `HTTP ${res.status}`, p.code, p.details)
  }
  const blob = await res.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = f.originalName
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 10_000)
}

export function VerificationPanel({ v }: { v: VerificationResult }) {
  const match = (a?: string, b?: string) => Boolean(a && b && a === b)
  return (
    <div className={v.valid ? 'rounded-lg border border-good/50 bg-good/8 p-3' : 'rounded-lg border border-crit/60 bg-crit/10 p-3'}>
      <div className="mb-2 flex flex-wrap items-center gap-2">
        <Badge tone={v.valid ? 'good' : 'crit'} icon={v.valid ? 'shieldCheck' : 'shieldAlert'}>{v.valid ? 'INTEGRITY VERIFIED' : 'INTEGRITY FAILURE'}</Badge>
        <span className="text-xs text-ink-2">{v.verdict}</span>
      </div>
      <KV rows={[
        ['Storage', <span key="s">{v.storage} · <span className="font-mono text-[11px]">{v.storageKey}</span></span>],
        ['Stored bytes', `${bytes(v.actualStoredBytes)} read / ${bytes(v.expectedStoredBytes)} expected`],
        ['SHA-256 expected', <Hash key="e" value={v.expectedStoredSha256} />],
        ['SHA-256 actual', <span key="a" className="flex items-center gap-2"><Hash value={v.actualStoredSha256} />{match(v.expectedStoredSha256, v.actualStoredSha256)
          ? <Badge tone="good" icon="check">match</Badge> : <Badge tone="crit" icon="x">mismatch</Badge>}</span>],
        ...(v.encrypted ? [
          ['AES-GCM tags', v.gcmAuthentication] as [string, string],
          ['Original SHA-256', <span key="o" className="flex items-center gap-2"><Hash value={v.actualOriginalSha256 ?? 'not computable (decryption refused)'} />
            {match(v.expectedOriginalSha256, v.actualOriginalSha256) ? <Badge tone="good" icon="check">match</Badge> : <Badge tone="crit" icon="x">mismatch</Badge>}</span>] as [string, React.ReactNode],
        ] : []),
        ['Checked in', `${ms(v.durationMs)} at ${dateTime(v.verifiedAt)}`],
      ]} />
    </div>
  )
}

export function FileDetails({ file, onChanged }: { file: FileView; onChanged?: (f: FileView) => void }) {
  const [f, setF] = useState(file)
  const [verify, setVerify] = useState<VerificationResult | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [audit, setAudit] = useState<AuditEntry[]>([])
  const [trace, setTrace] = useState<string | undefined>(file.traceId)

  const reload = async () => {
    const fresh = await api<FileView>(`/api/v1/files/${file.id}`)
    setF(fresh)
    onChanged?.(fresh)
    setAudit(await api<AuditEntry[]>(`/api/v1/files/${file.id}/audit`))
  }

  useEffect(() => {
    setF(file)
    setVerify(null)
    setTrace(file.traceId)
    void api<AuditEntry[]>(`/api/v1/files/${file.id}/audit`).then(setAudit).catch(() => setAudit([]))
  }, [file])

  const doVerify = async () => {
    setBusy('verify')
    setError(null)
    try {
      const r = await api<VerificationResult>(`/api/v1/files/${f.id}/verify`)
      setVerify(r)
      await reload()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(null)
    }
  }

  const doDownload = async () => {
    setBusy('download')
    setError(null)
    try {
      await downloadFile(f)
    } catch (e) {
      setError(`Download refused: ${errorMessage(e)}`)
      await reload().catch(() => undefined)
    } finally {
      setBusy(null)
    }
  }

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2">
        <Button variant="primary" icon="shieldCheck" busy={busy === 'verify'} onClick={doVerify}>Verify integrity</Button>
        <Button icon="download" busy={busy === 'download'} onClick={doDownload}>Download</Button>
        {f.status === 'CORRUPTED'
          ? <Badge tone="crit" icon="shieldAlert">CORRUPTED — quarantined</Badge>
          : f.lastVerifyOk ? <Badge tone="good" icon="shieldCheck">last check OK</Badge> : null}
        {f.encrypted && <Badge tone="accent" icon="lock">AES-256-GCM at rest</Badge>}
        {f.failover && <Badge tone="warn" icon="route">failover {f.intendedStorage} → {f.storageBackend}</Badge>}
      </div>
      <ErrorNote>{error}</ErrorNote>
      {verify && <VerificationPanel v={verify} />}

      <KV rows={[
        ['File', <span key="n" className="break-all">{f.originalName}</span>],
        ['Category', <CategoryTag key="c" category={f.category} />],
        ['Size', `${bytes(f.sizeBytes)} (${f.sizeBytes.toLocaleString()} B) · stored ${bytes(f.storedSizeBytes)}`],
        ['Storage', <span key="s" className="flex flex-wrap items-center gap-2"><StorageTag storage={f.storageBackend} /><span className="font-mono text-[11px] text-ink-3">{f.storageKey}</span></span>],
        ['Policy primary', f.intendedStorage],
        ['Region / severity', [f.region, f.severity].filter(Boolean).join(' · ') || '—'],
        ['Original SHA-256', <Hash key="o" value={f.originalSha256} label="SHA-256 before encryption" />],
        ['Stored SHA-256', <Hash key="st" value={f.storedSha256} label="SHA-256 of the bytes in storage" />],
        ['Uploaded', `${dateTime(f.createdAt)} by ${f.uploadedBy}`],
        ['File id', <Hash key="id" value={f.id} />],
        ['Trace id', f.traceId ? <button key="t" type="button" className="font-mono text-[11px] text-accent hover:underline" onClick={() => setTrace(f.traceId)}>{f.traceId}</button> : '—'],
        ...(Object.keys(f.attributes ?? {}).length ? [['Attributes', <code key="a" className="break-all font-mono text-[11px] text-ink-2">{JSON.stringify(f.attributes)}</code>] as [string, React.ReactNode]] : []),
      ]} />

      {trace && (
        <div>
          <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-ink-3">Execution timeline (upload)</h3>
          <TraceTimeline traceId={trace} />
        </div>
      )}

      <div>
        <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-ink-3">Audit trail (immutable, hash-chained)</h3>
        {audit.length === 0 ? <p className="text-xs text-ink-3">No audit entries.</p> : (
          <ul className="space-y-1">
            {audit.map((a) => (
              <li key={a.id} className="grid grid-cols-[auto_auto_1fr] items-baseline gap-2 text-xs">
                <span className="num text-ink-3">{dateTime(a.ts)}</span>
                <Badge tone={a.status === 'SUCCESS' ? 'neutral' : a.status === 'DENIED' || a.status === 'FAILURE' ? 'crit' : 'neutral'}>{a.action} · {a.status}</Badge>
                <span className="min-w-0 truncate text-ink-2" title={a.details}>
                  {a.actor}{a.clientIp ? ` @ ${a.clientIp}` : ''} · <span className="font-mono text-[11px] text-ink-3">#{shortHash(a.entryHash, 6)}</span>
                </span>
              </li>
            ))}
          </ul>
        )}
      </div>
    </div>
  )
}
