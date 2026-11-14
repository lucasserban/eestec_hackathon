import { useEffect, useState } from 'react'
import { api, errorMessage } from '../api'
import { usePoll } from '../hooks'
import type { FileView, Overview, Page, Storage, VerificationResult } from '../types'
import { STORAGES } from '../types'
import { bytes, dateTime, ms, num } from '../format'
import { Badge, Button, Card, CategoryTag, Empty, ErrorNote, Field, HealthPill, KV, Modal, ProgressBar, Segmented, Stat, StorageTag, Td, Th, Toggle, cx, inputClass } from '../components/ui'
import { Icon } from '../components/icons'
import { FileDetails, VerificationPanel, downloadFile } from '../components/FileDetails'

type Mode = 'OFF' | 'NORMAL' | 'STORM'

interface SimStatus {
  recorded: { meterMode: Mode; faultMode: Mode }
  reachable: boolean
  error?: string
  simulator?: {
    meterMode: Mode; faultMode: Mode; targetReadingsPerSecond: number; targetFaultsPerMinute: number; ackRatePerSecond: number
    generated: number; created: number; duplicatesAcknowledged: number; retries: number; rejected: number; inFlight: number
    pendingRetry: number; latencyMs: { p50?: number; p95?: number; p99?: number }; faultsUploaded: number; faultsFailed: number
    errors: Record<string, number>; lastError?: string
  }
}

export function ChaosTab({ overview, onChanged }: { overview?: Overview; onChanged: () => void }) {
  return (
    <div className="space-y-6 md:space-y-8">
      <div className="flex flex-wrap items-center gap-3">
        <h1 className="text-base font-semibold">Hackathon demo & chaos control</h1>
        <span className="text-xs text-ink-3">Prove every guarantee live: storms, duplicates, outages, tampering.</span>
      </div>
      <div className="grid gap-5 md:gap-6 xl:grid-cols-2">
        <SimulatorCard onChanged={onChanged} />
        <LedgerCard />
        <OutageCard overview={overview} onChanged={onChanged} />
        <TamperCard />
        <BenchmarkCard />
        <AuditChainCard />
      </div>
    </div>
  )
}

function SimulatorCard({ onChanged }: { onChanged: () => void }) {
  const sim = usePoll<SimStatus>('/api/v1/simulator/status', 2000)
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [dupCount, setDupCount] = useState(50)
  const [dupResult, setDupResult] = useState<Record<string, unknown> | null>(null)
  const st = sim.data?.simulator

  const setMode = async (body: { meterMode?: Mode; faultMode?: Mode }) => {
    setBusy('mode')
    setError(null)
    try {
      await api('/api/v1/simulator/mode', { method: 'PUT', json: body })
      await sim.refresh()
      onChanged()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(null)
    }
  }

  const replay = async () => {
    setBusy('dup')
    setError(null)
    try {
      setDupResult(await api<Record<string, unknown>>('/api/v1/simulator/duplicates', { json: { count: dupCount } }))
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(null)
    }
  }

  const replayInfo = dupResult?.replay as Record<string, number | string> | undefined
  const before = dupResult?.ledgerBefore as Record<string, number> | undefined
  const after = dupResult?.ledgerAfter as Record<string, number> | undefined

  return (
    <Card title="Smart-meter simulator" subtitle="Readings travel through the HTTPS gateway with an API key, exactly like field devices"
          actions={sim.data && (sim.data.reachable ? <Badge tone="good" icon="checkCircle">connected</Badge> : <Badge tone="crit" icon="xCircle">unreachable</Badge>)}>
      <div className="space-y-4">
        <Field label="Meter readings">
          <Segmented<Mode> value={st?.meterMode ?? sim.data?.recorded.meterMode ?? 'NORMAL'} onChange={(m) => setMode({ meterMode: m })}
                           options={[{ value: 'OFF', label: 'Off' }, { value: 'NORMAL', label: 'Normal · 5/s' }, { value: 'STORM', label: 'Storm 10× · 50/s' }]} />
        </Field>
        <Field label="Fault records from substations (1–10 MB each)">
          <Segmented<Mode> value={st?.faultMode ?? sim.data?.recorded.faultMode ?? 'OFF'} onChange={(m) => setMode({ faultMode: m })}
                           options={[{ value: 'OFF', label: 'Off' }, { value: 'NORMAL', label: 'Normal · 4/min' }, { value: 'STORM', label: 'Storm 10× · 40/min' }]} />
        </Field>
        {st && (
          <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
            <Stat label="Acknowledged/s" value={num(st.ackRatePerSecond, 1)} hint={`target ${num(st.targetReadingsPerSecond)}/s`} />
            <Stat label="Stored" value={num(st.created)} hint={`${num(st.generated)} generated`} />
            <Stat label="Retries" value={num(st.retries)} hint={`${num(st.pendingRetry)} waiting · 0 lost`} tone={st.pendingRetry > 0 ? 'warn' : undefined} />
            <Stat label="Client p95" value={ms(st.latencyMs.p95)} hint={`${num(st.faultsUploaded)} faults uploaded`} />
          </div>
        )}
        {st?.lastError && <p className="truncate text-[11px] text-ink-3" title={st.lastError}>Last transient error: {st.lastError}</p>}

        <div className="rounded-lg border border-line bg-card-2 p-3">
          <div className="flex flex-wrap items-end gap-2">
            <Field label="Replay acknowledged readings">
              <input type="number" min={1} max={1000} className={cx(inputClass, 'w-24')} value={dupCount} onChange={(e) => setDupCount(Number(e.target.value) || 50)} />
            </Field>
            <Button variant="primary" icon="copy" busy={busy === 'dup'} onClick={replay}>Send duplicate batch</Button>
          </div>
          <p className="mt-2 text-[11px] text-ink-3">Re-sends readings FileGrid already confirmed, byte-for-byte (as a meter would after a lost ACK). Expected: all recognised, none stored again.</p>
          {replayInfo && (
            <div className="mt-3 space-y-2">
              <div className="flex flex-wrap items-center gap-2">
                <Badge tone={Number(replayInfo.created) === 0 ? 'good' : 'crit'} icon={Number(replayInfo.created) === 0 ? 'shieldCheck' : 'alert'}>
                  {Number(replayInfo.created) === 0 ? 'ZERO DUPLICATION' : 'DUPLICATES STORED'}
                </Badge>
                <span className="text-xs text-ink-2">sent {String(replayInfo.sent)} · recognised as duplicates {String(replayInfo.duplicates)} · newly stored {String(replayInfo.created)} · errors {String(replayInfo.errors)}</span>
              </div>
              {before && after && (
                <KV rows={[
                  ['Stored readings', `${num(before.stored_readings)} → ${num(after.stored_readings)} (new traffic only)`],
                  ['Duplicates blocked (ledger)', `${num(before.duplicates_blocked)} → ${num(after.duplicates_blocked)}`],
                  ['Duplicate rows persisted', <Badge key="d" tone={after.duplicate_readings_persisted === 0 ? 'good' : 'crit'}>{num(after.duplicate_readings_persisted)}</Badge>],
                ]} />
              )}
            </div>
          )}
        </div>
        <ErrorNote>{error ?? (sim.data && !sim.data.reachable ? `Simulator unreachable: ${sim.data.error}` : null)}</ErrorNote>
      </div>
    </Card>
  )
}

function LedgerCard() {
  const ledger = usePoll<Record<string, number | string>>('/api/v1/meter-readings/integrity', 4000)
  const d = ledger.data
  return (
    <Card title="Meter reading ledger — zero loss, zero duplication" subtitle="Live proof from the database (UNIQUE constraints + claim/commit ledger)">
      {!d ? <Empty>Loading…</Empty> : (
        <div className="space-y-3">
          <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
            <Stat label="Stored readings" value={num(Number(d.stored_readings))} />
            <Stat label="Duplicate rows persisted" value={num(Number(d.duplicate_readings_persisted))} tone={Number(d.duplicate_readings_persisted) === 0 ? 'good' : 'crit'} />
            <Stat label="Duplicates blocked" value={num(Number(d.duplicates_blocked))} hint={`${num(Number(d.duplicates_blocked_10m))} in the last 10 min`} />
            <Stat label="Committed receipts" value={num(Number(d.committed_receipts))} />
            <Stat label="In-flight claims" value={num(Number(d.pending_claims))} />
            <Stat label="Readings w/o receipt" value={num(Number(d.readings_without_receipt))} tone={Number(d.readings_without_receipt) === 0 ? 'good' : 'crit'} />
          </div>
          <p className="text-[11px] text-ink-3">{String(d.guarantee)}. A meter retry after a timeout returns the original receipt (HTTP 200, duplicate=true) instead of storing a second copy; a failed write releases the claim so the retry can succeed — nothing is lost.</p>
        </div>
      )}
    </Card>
  )
}

function OutageCard({ overview, onChanged }: { overview?: Overview; onChanged: () => void }) {
  const [error, setError] = useState<string | null>(null)
  const [latency, setLatency] = useState<Record<Storage, number>>({ S3: 0, FTP: 0, DB: 0 })
  const set = async (s: Storage, body: { down?: boolean; latencyMs?: number }) => {
    setError(null)
    try {
      await api(`/api/v1/chaos/storage/${s}`, { method: 'PUT', json: body })
      onChanged()
    } catch (e) {
      setError(errorMessage(e))
    }
  }
  return (
    <Card title="Storage outage simulator" subtitle="Disable a backend (all replicas within 2 s). Writes fail over; other categories keep flowing.">
      <div className="space-y-3">
        {STORAGES.map((s) => {
          const snap = overview?.storages.find((x) => x.storage === s)
          return (
            <div key={s} className="flex flex-wrap items-center gap-3 rounded-lg border border-line bg-card-2 px-3 py-2.5">
              <StorageTag storage={s} />
              {snap && <HealthPill status={snap.status} label="" />}
              {snap && <span className="text-[11px] text-ink-3">circuit {snap.circuit} · probe {ms(snap.latencyMs)}</span>}
              <span className="ml-auto flex flex-wrap items-center gap-3">
                <label className="flex items-center gap-1.5 text-[11px] text-ink-3">
                  +latency
                  <input type="number" min={0} max={30000} step={100} className={cx(inputClass, 'h-7 w-20')} value={latency[s]}
                         onChange={(e) => setLatency({ ...latency, [s]: Number(e.target.value) || 0 })}
                         onBlur={() => set(s, { latencyMs: latency[s] })} />
                  ms
                </label>
                <Toggle checked={Boolean(snap?.simulatedOutage)} onChange={(v) => set(s, { down: v })} label="Outage" />
              </span>
            </div>
          )
        })}
        <ErrorNote>{error}</ErrorNote>
        <p className="text-[11px] leading-relaxed text-ink-3">
          For a real outage: <code className="font-mono">docker compose stop minio</code> (or <code className="font-mono">ftp-server</code>, <code className="font-mono">blobstore-db</code>).
          Watch the header turn red, the STORAGE_DOWN alert fire, new files land on the fallback (marked “failover”), and files already confirmed elsewhere stay downloadable.
        </p>
      </div>
    </Card>
  )
}

function TamperCard() {
  const files = usePoll<Page<FileView>>('/api/v1/files?size=30', 8000)
  const [selected, setSelected] = useState<string>('')
  const [offset, setOffset] = useState('')
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [tamper, setTamper] = useState<Record<string, unknown> | null>(null)
  const [verify, setVerify] = useState<VerificationResult | null>(null)
  const [details, setDetails] = useState<FileView | null>(null)
  const file = files.data?.items.find((f) => f.id === selected)

  useEffect(() => {
    if (!selected && files.data?.items.length) setSelected(files.data.items[0].id)
  }, [files.data, selected])

  const run = async (what: 'tamper' | 'verify' | 'download') => {
    if (!file) return
    setBusy(what)
    setError(null)
    try {
      if (what === 'tamper') {
        setVerify(null)
        setTamper(await api<Record<string, unknown>>(`/api/v1/chaos/tamper/${file.id}`, { json: offset ? { offset: Number(offset) } : {} }))
      } else if (what === 'verify') {
        setVerify(await api<VerificationResult>(`/api/v1/files/${file.id}/verify`))
        files.refresh()
      } else {
        await downloadFile(file)
      }
    } catch (e) {
      setError(`${what === 'download' ? 'Download refused' : 'Failed'}: ${errorMessage(e)}`)
      files.refresh()
    } finally {
      setBusy(null)
    }
  }

  return (
    <Card title="Tamper / corruption test" subtitle="Flip one byte directly inside the storage backend — FileGrid's metadata is not touched">
      <div className="space-y-3">
        <div className="grid grid-cols-[1fr_110px] gap-2">
          <Field label="Target file">
            <select className={inputClass} value={selected} onChange={(e) => { setSelected(e.target.value); setTamper(null); setVerify(null) }}>
              {(files.data?.items ?? []).map((f) => (
                <option key={f.id} value={f.id}>{f.status === 'CORRUPTED' ? '⚠ ' : ''}{f.originalName} · {f.storageBackend} · {bytes(f.sizeBytes)}</option>
              ))}
            </select>
          </Field>
          <Field label="Byte offset">
            <input className={inputClass} placeholder="middle" value={offset} onChange={(e) => setOffset(e.target.value.replace(/\D/g, ''))} />
          </Field>
        </div>
        {file && (
          <div className="flex flex-wrap items-center gap-2 text-[11px] text-ink-3">
            <CategoryTag category={file.category} /> · <StorageTag storage={file.storageBackend} /> · {file.encrypted ? 'encrypted (AES-GCM segments)' : 'plaintext'} · uploaded {dateTime(file.createdAt)}
            <button type="button" className="text-accent hover:underline" onClick={() => setDetails(file)}>details</button>
          </div>
        )}
        <div className="flex flex-wrap gap-2">
          <Button variant="danger" icon="bug" busy={busy === 'tamper'} disabled={!file} onClick={() => run('tamper')}>1 · Flip a byte in storage</Button>
          <Button variant="primary" icon="shieldCheck" busy={busy === 'verify'} disabled={!file} onClick={() => run('verify')}>2 · Verify integrity</Button>
          <Button icon="download" busy={busy === 'download'} disabled={!file} onClick={() => run('download')}>3 · Try to download</Button>
        </div>
        {tamper && (
          <div className="rounded-md border border-serious/50 bg-serious/10 px-3 py-2 text-xs text-ink-2">
            <Icon name="bug" size={13} className="mr-1 inline text-serious" />
            Byte at offset <strong className="num text-ink">{String(tamper.offset)}</strong> of <span className="font-mono">{String(tamper.key)}</span> on <strong className="text-ink">{String(tamper.storage)}</strong> changed {String(tamper.originalByte)} → {String(tamper.newByte)}. Metadata untouched.
          </div>
        )}
        {verify && <VerificationPanel v={verify} />}
        {files.data && files.data.items.length === 0 && <Empty>Upload a file first (Files tab).</Empty>}
        <ErrorNote>{error}</ErrorNote>
      </div>
      <Modal open={details !== null} onClose={() => setDetails(null)} title={details?.originalName ?? ''} wide>
        {details && <FileDetails file={details} />}
      </Modal>
    </Card>
  )
}

interface BenchRun {
  id?: string
  status: string
  progress?: number
  total_steps?: number
  error?: string
  results?: { rows: { storage: Storage; sizeClass: string; objectBytes: number; samples: number; errors: number; writeP50Ms?: number; writeP95Ms?: number; readP50Ms?: number; readP95Ms?: number; writeMBps?: number; readMBps?: number; firstError?: string }[] }
}

function BenchmarkCard() {
  const latest = usePoll<BenchRun>('/api/v1/benchmark/latest', 2000)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [large, setLarge] = useState('64')
  const run = latest.data
  const running = run?.status === 'RUNNING'
  const start = async () => {
    setBusy(true)
    setError(null)
    try {
      await api('/api/v1/benchmark/run', { json: { largeMb: Number(large) } })
      latest.refresh()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <Card title="Benchmark all storages" subtitle="Write + read-back + delete of synthetic payloads on S3, FTP and DB: 40 × 10 KB, 10 × 2 MB, 2 × large"
          actions={<>
            <select className={cx(inputClass, 'h-8 w-auto')} value={large} onChange={(e) => setLarge(e.target.value)} aria-label="Large object size">
              <option value="32">large 32 MB</option><option value="64">large 64 MB</option><option value="128">large 128 MB</option><option value="256">large 256 MB</option>
            </select>
            <Button variant="primary" icon="zap" busy={busy || running} onClick={start}>{running ? 'Running…' : 'Run benchmark'}</Button>
          </>}>
      <div className="space-y-3">
        {running && run && (
          <div className="space-y-1">
            <ProgressBar ratio={(run.progress ?? 0) / Math.max(1, run.total_steps ?? 1)} active />
            <p className="text-[11px] text-ink-3">{run.progress} / {run.total_steps} operations</p>
          </div>
        )}
        {run?.status === 'FAILED' && <ErrorNote>{run.error}</ErrorNote>}
        {run?.results?.rows?.length ? (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[620px]">
              <thead><tr><Th>Storage</Th><Th>Size</Th><Th right>Write p50</Th><Th right>Write p95</Th><Th right>Read p50</Th><Th right>Write MB/s</Th><Th right>Read MB/s</Th><Th right>Errors</Th></tr></thead>
              <tbody>
                {run.results.rows.map((r) => (
                  <tr key={r.storage + r.sizeClass} title={r.firstError}>
                    <Td><StorageTag storage={r.storage} /></Td>
                    <Td>{r.sizeClass} <span className="text-ink-3">({bytes(r.objectBytes, 0)})</span></Td>
                    <Td right>{ms(r.writeP50Ms)}</Td><Td right>{ms(r.writeP95Ms)}</Td><Td right>{ms(r.readP50Ms)}</Td>
                    <Td right>{num(r.writeMBps, 1)}</Td><Td right>{num(r.readMBps, 1)}</Td>
                    <Td right className={r.errors > 0 ? 'text-[#ff8f8f]' : ''}>{r.errors}</Td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : !running && <Empty>No benchmark yet. Results feed the storage-suitability analysis (Business & Grid tab).</Empty>}
        <ErrorNote>{error}</ErrorNote>
      </div>
    </Card>
  )
}

function AuditChainCard() {
  const [busy, setBusy] = useState(false)
  const [report, setReport] = useState<{ valid: boolean; entriesChecked: number; firstBrokenId?: number; message: string } | null>(null)
  const [error, setError] = useState<string | null>(null)
  const check = async () => {
    setBusy(true)
    setError(null)
    try {
      setReport(await api('/api/v1/audit/verify-chain'))
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <Card title="Audit trail integrity" subtitle="Append-only table (DB trigger) + SHA-256 hash chain over every entry"
          actions={<Button variant="primary" icon="shieldCheck" busy={busy} onClick={check}>Verify hash chain</Button>}>
      {report ? (
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <Badge tone={report.valid ? 'good' : 'crit'} icon={report.valid ? 'shieldCheck' : 'shieldAlert'}>{report.valid ? 'CHAIN INTACT' : 'CHAIN BROKEN'}</Badge>
          <span className="text-ink-2">{num(report.entriesChecked)} entries recomputed — {report.message}</span>
        </div>
      ) : <p className="text-xs text-ink-3">Recomputes SHA-256(previous hash | entry) for every audit row. Any edited or deleted row (even by a DBA) breaks the chain at that entry.</p>}
      <div className="mt-2"><ErrorNote>{error}</ErrorNote></div>
    </Card>
  )
}
