import { useRef, useState, useSyncExternalStore } from 'react'
import { api, currentRole } from '../api'
import { usePoll } from '../hooks'
import type { Category, FileView, Page } from '../types'
import { CATEGORY_LABEL, MANUAL_CATEGORIES, REGIONS, SEVERITIES, STORAGES, CATEGORIES } from '../types'
import { uploads, syntheticFile, type UploadItem } from '../uploader'
import { bytes, dateTime } from '../format'
import { Badge, Button, Card, CategoryTag, Empty, ErrorNote, Field, Modal, ProgressBar, StorageTag, Td, Th, Toggle, cx, inputClass } from '../components/ui'
import { Icon } from '../components/icons'
import { FileDetails } from '../components/FileDetails'
import { TraceTimeline } from '../components/TraceTimeline'

function useUploads() {
  useSyncExternalStore(uploads.subscribe, uploads.getVersion)
  return uploads
}

export function FilesTab() {
  const role = currentRole()
  if (role === 'FIELD') {
    return <FieldMobileView />
  }
  if (role === 'DISPATCH') {
    return (
      <div className="space-y-6 md:space-y-8">
        <FileBrowser priorityMode />
        <UploadPanel />
      </div>
    )
  }
  return (
    <div className="space-y-6 md:space-y-8">
      <UploadPanel />
      <FileBrowser />
    </div>
  )
}

/**
 * Mobile-first, large-touch interface designed for field crews (role FIELD).
 * Only exposes FAULT_RECORDS and DRONE_VIDEOS with 1-tap presets and camera capture.
 */
function FieldMobileView() {
  const mgr = useUploads()
  const [category, setCategory] = useState<'FAULT_RECORDS' | 'DRONE_VIDEOS'>('DRONE_VIDEOS')
  const [region, setRegion] = useState<string>('Dobrogea')
  const [severity, setSeverity] = useState<string>('HIGH')
  const [reference, setReference] = useState('')
  const fileInput = useRef<HTMLInputElement>(null)
  const cameraInput = useRef<HTMLInputElement>(null)

  const meta = () => ({
    category,
    region: region || 'Dobrogea',
    severity: category === 'FAULT_RECORDS' ? severity : undefined,
    reference: reference || undefined,
  })

  const addFiles = (files: FileList | File[]) => {
    Array.from(files).forEach((f) => mgr.add(f, meta()))
  }

  return (
    <div className="mx-auto max-w-lg space-y-4">
      <div className="rounded-xl border border-line bg-card p-4 shadow-sm">
        <div className="mb-3 flex items-center justify-between">
          <div>
            <h1 className="text-base font-semibold text-ink">Field Crew Mobile Upload</h1>
            <p className="text-xs text-ink-3">Resumable 5 MB chunks · auto-resumes when field signal drops</p>
          </div>
          <Badge tone="good" icon="bolt">FIELD</Badge>
        </div>

        {/* Step 1: Big 2-button selector (Drone Video vs Fault Record) */}
        <div className="mb-4 grid grid-cols-2 gap-2.5">
          <button
            type="button"
            onClick={() => setCategory('DRONE_VIDEOS')}
            className={cx(
              'flex flex-col items-center justify-center gap-1.5 rounded-xl border-2 p-4 text-center transition-all',
              category === 'DRONE_VIDEOS'
                ? 'border-accent bg-accent/12 text-ink shadow-sm'
                : 'border-line bg-page text-ink-2 hover:border-edge'
            )}
          >
            <Icon name="upload" size={24} className={category === 'DRONE_VIDEOS' ? 'text-accent' : 'text-ink-3'} />
            <span className="text-sm font-semibold">Drone Video</span>
            <span className="text-[11px] text-ink-3">100 MB – 1 GB+ · LEA inspection</span>
          </button>

          <button
            type="button"
            onClick={() => setCategory('FAULT_RECORDS')}
            className={cx(
              'flex flex-col items-center justify-center gap-1.5 rounded-xl border-2 p-4 text-center transition-all',
              category === 'FAULT_RECORDS'
                ? 'border-accent bg-accent/12 text-ink shadow-sm'
                : 'border-line bg-page text-ink-2 hover:border-edge'
            )}
          >
            <Icon name="zap" size={24} className={category === 'FAULT_RECORDS' ? 'text-accent' : 'text-ink-3'} />
            <span className="text-sm font-semibold">Fault Record</span>
            <span className="text-[11px] text-ink-3">1 – 10 MB · COMTRADE / trip log</span>
          </button>
        </div>

        {/* Step 2: Touch pills for Region */}
        <div className="mb-3 space-y-1.5">
          <span className="text-[11px] font-medium uppercase tracking-wide text-ink-3">Region</span>
          <div className="grid grid-cols-3 gap-2">
            {REGIONS.map((r) => (
              <button
                key={r}
                type="button"
                onClick={() => setRegion(r)}
                className={cx(
                  'rounded-lg border py-2.5 text-xs font-medium transition-colors',
                  region === r ? 'border-accent bg-accent/15 text-ink' : 'border-line bg-page text-ink-2'
                )}
              >
                {r}
              </button>
            ))}
          </div>
        </div>

        {/* Step 3: Touch pills for Severity (when Fault Record is selected) */}
        {category === 'FAULT_RECORDS' && (
          <div className="mb-3 space-y-1.5">
            <span className="text-[11px] font-medium uppercase tracking-wide text-ink-3">Fault Severity</span>
            <div className="grid grid-cols-4 gap-1.5">
              {SEVERITIES.map((s) => (
                <button
                  key={s}
                  type="button"
                  onClick={() => setSeverity(s)}
                  className={cx(
                    'rounded-lg border py-2 text-xs font-medium transition-colors',
                    severity === s
                      ? s === 'CRITICAL'
                        ? 'border-crit bg-crit/15 text-ink'
                        : 'border-accent bg-accent/15 text-ink'
                      : 'border-line bg-page text-ink-2'
                  )}
                >
                  {s}
                </button>
              ))}
            </div>
          </div>
        )}

        <div className="mb-4">
          <Field label="Station / Pole / Mission ID (optional)">
            <input
              className={cx(inputClass, 'h-10 text-sm')}
              placeholder={category === 'DRONE_VIDEOS' ? 'e.g. LEA-110KV-DOB-ST42' : 'e.g. ST-DOB-042'}
              value={reference}
              onChange={(e) => setReference(e.target.value)}
            />
          </Field>
        </div>

        {/* Step 4: Large Mobile Upload / Camera Buttons */}
        <div className="space-y-2.5">
          <button
            type="button"
            onClick={() => fileInput.current?.click()}
            className="flex w-full items-center justify-center gap-2.5 rounded-xl bg-accent px-4 py-3.5 text-sm font-semibold text-white shadow-sm active:scale-[0.99]"
          >
            <Icon name="upload" size={18} />
            {category === 'DRONE_VIDEOS' ? 'Select Drone Video from Device' : 'Select Fault Record File'}
          </button>
          <input
            ref={fileInput}
            type="file"
            multiple
            accept={category === 'DRONE_VIDEOS' ? 'video/*,.mp4,.mov,.mkv' : '*/*'}
            className="hidden"
            onChange={(e) => {
              if (e.target.files) addFiles(e.target.files)
              e.target.value = ''
            }}
          />

          {category === 'DRONE_VIDEOS' && (
            <>
              <button
                type="button"
                onClick={() => cameraInput.current?.click()}
                className="flex w-full items-center justify-center gap-2 rounded-xl border border-edge bg-card-2 px-4 py-3 text-xs font-medium text-ink hover:bg-page"
              >
                📷 Record Inspection Video with Camera
              </button>
              <input
                ref={cameraInput}
                type="file"
                accept="video/*"
                capture="environment"
                className="hidden"
                onChange={(e) => {
                  if (e.target.files) addFiles(e.target.files)
                  e.target.value = ''
                }}
              />
            </>
          )}
        </div>

        {/* Quick 1-tap synthetic test files for demo */}
        <div className="mt-4 border-t border-line pt-3">
          <div className="mb-2 text-[11px] text-ink-3">Quick 1-tap demo uploads:</div>
          <div className="grid grid-cols-2 gap-2">
            <Button
              className="h-9 justify-center text-xs"
              onClick={() => mgr.add(syntheticFile('fault', 4), { ...meta(), category: 'FAULT_RECORDS', region: region || 'Dobrogea', severity })}
            >
              ⚡ Send Fault (4 MB)
            </Button>
            <Button
              className="h-9 justify-center text-xs"
              onClick={() => mgr.add(syntheticFile('drone', 128), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}
            >
              🚁 Send Drone (128 MB)
            </Button>
          </div>
          <div className="mt-3">
            <Toggle
              checked={mgr.flaky}
              onChange={(v) => mgr.setFlaky(v)}
              label={<span>Simulate weak 4G field signal <span className="text-ink-3">(30% chunk drops)</span></span>}
            />
          </div>
        </div>
      </div>

      <Card title="Active & Recent Field Transfers" subtitle={`${mgr.items.filter((i) => i.state !== 'completed').length} in progress`}>
        {mgr.items.length === 0 ? <Empty>No field uploads yet. Tap one of the buttons above to start.</Empty> : (
          <ul className="max-h-[460px] space-y-3 overflow-y-auto pr-1">
            {mgr.items.map((it) => <UploadRow key={it.key} it={it} />)}
          </ul>
        )}
      </Card>
    </div>
  )
}

function UploadPanel() {
  const mgr = useUploads()
  const [category, setCategory] = useState<Category>('FAULT_RECORDS')
  const [region, setRegion] = useState<string>('Dobrogea')
  const [severity, setSeverity] = useState<string>('HIGH')
  const [reference, setReference] = useState('')
  const [drag, setDrag] = useState(false)
  const input = useRef<HTMLInputElement>(null)

  const meta = () => ({
    category,
    region: region || undefined,
    severity: category === 'FAULT_RECORDS' ? severity : undefined,
    reference: reference || undefined,
  })

  const addFiles = (files: FileList | File[]) => {
    Array.from(files).forEach((f) => mgr.add(f, meta()))
  }

  return (
    <div className="grid gap-5 md:gap-7 lg:grid-cols-[minmax(0,1.15fr)_minmax(0,0.85fr)]">
      <Card title="Upload" info="Resumable 5 MB chunks with per-chunk SHA-256 · survives drops and reloads">
        <div className="space-y-3">
          <div className="grid grid-cols-2 gap-3">
            <Field label="Category">
              <select className={inputClass} value={category} onChange={(e) => setCategory(e.target.value as Category)}>
                {MANUAL_CATEGORIES.map((c) => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
              </select>
            </Field>
            <Field label="Region">
              <select className={inputClass} value={region} onChange={(e) => setRegion(e.target.value)}>
                {category !== 'FAULT_RECORDS' && <option value="">—</option>}
                {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
              </select>
            </Field>
            {category === 'FAULT_RECORDS' && (
              <Field label="Severity">
                <select className={inputClass} value={severity} onChange={(e) => setSeverity(e.target.value)}>
                  {SEVERITIES.map((s) => <option key={s} value={s}>{s}</option>)}
                </select>
              </Field>
            )}
            <Field label="Reference">
              <input className={inputClass} placeholder={category === 'CONNECTION_DOCS' ? 'Request no.' : 'Incident / mission id'} value={reference} onChange={(e) => setReference(e.target.value)} />
            </Field>
          </div>
          {category === 'CONNECTION_DOCS' && (
            <p className="flex items-start gap-2 rounded-md border border-accent/30 bg-accent/8 px-3 py-2 text-[11px] text-ink-2">
              <Icon name="lock" size={14} className="mt-0.5 shrink-0 text-accent" />
              Personal data: encrypted with AES-256-GCM inside FileGrid before it reaches any storage; every upload, download and verification is audited.
            </p>
          )}

          <div
            onDragOver={(e) => { e.preventDefault(); setDrag(true) }}
            onDragLeave={() => setDrag(false)}
            onDrop={(e) => { e.preventDefault(); setDrag(false); addFiles(e.dataTransfer.files) }}
            className={cx('flex flex-col items-center justify-center gap-2 rounded-lg border border-dashed px-4 py-6 text-center transition-colors',
              drag ? 'border-accent bg-accent/8' : 'border-edge bg-page')}
          >
            <Icon name="upload" size={22} className="text-ink-3" />
            <p className="text-xs text-ink-2">Drop files here or</p>
            <Button variant="primary" icon="upload" onClick={() => input.current?.click()}>Choose files</Button>
            <input ref={input} type="file" multiple className="hidden" onChange={(e) => { if (e.target.files) addFiles(e.target.files); e.target.value = '' }} />
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <span className="text-[11px] text-ink-3">Test files:</span>
            <Button className="h-7" onClick={() => mgr.add(syntheticFile('fault', 4), { ...meta(), category: 'FAULT_RECORDS', region: region || 'Dobrogea', severity })}>Fault 4 MB</Button>
            <Button className="h-7" onClick={() => mgr.add(syntheticFile('doc', 2), { ...meta(), category: 'CONNECTION_DOCS', severity: undefined })}>PII doc 2 MB</Button>
            <Button className="h-7" onClick={() => mgr.add(syntheticFile('drone', 128), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}>Drone 128 MB</Button>
            <Button className="h-7" onClick={() => mgr.add(syntheticFile('drone', 512), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}>Drone 512 MB</Button>
          </div>
          <Toggle checked={mgr.flaky} onChange={(v) => mgr.setFlaky(v)}
                  label="Unstable field link" info="Randomly kills 30% of chunk transfers." />
        </div>
      </Card>

      <Card title="Transfers" subtitle={`${mgr.items.filter((i) => i.state !== 'completed').length} active`}
        className="flex min-w-0 flex-col lg:h-0 lg:min-h-full" bodyClassName="min-h-0 flex-1 overflow-y-auto">
        {mgr.items.length === 0 ? <Empty>No uploads yet.</Empty> : (
          <ul className="max-h-[460px] space-y-3 pr-1 lg:max-h-none">
            {mgr.items.map((it) => <UploadRow key={it.key} it={it} />)}
          </ul>
        )}
      </Card>
    </div>
  )
}

function stateTone(s: UploadItem['state']) {
  return s === 'completed' ? 'good' : s === 'failed' ? 'crit' : s === 'offline' || s === 'retrying' ? 'warn' : s === 'paused' ? 'neutral' : 'accent'
}

function FilterCell({ children, right }: { children?: React.ReactNode; right?: boolean }) {
  return <th className={cx('border-b border-line px-3 py-2 font-normal md:px-4', right ? 'text-right' : 'text-left')}>{children}</th>
}

function CopySha({ sha }: { sha: string }) {
  const [copied, setCopied] = useState(false)
  return (
    <button
      type="button"
      title={`${sha} (click to copy)`}
      onClick={() => {
        void navigator.clipboard?.writeText(sha).then(() => {
          setCopied(true)
          setTimeout(() => setCopied(false), 1200)
        })
      }}
      className="font-mono text-ink-3 hover:text-ink"
    >
      sha256 {sha.slice(0, 12)}…{copied && <span className="ml-2 text-accent">copied</span>}
    </button>
  )
}

function UploadRow({ it }: { it: UploadItem }) {
  const mgr = uploads
  const [traceOpen, setTraceOpen] = useState(false)
  const p = mgr.progress(it)
  const active = ['uploading', 'retrying', 'starting', 'assembling'].includes(it.state)
  return (
    <li className="space-y-1.5 rounded-lg border border-line bg-card-2 p-3">
      <div className="flex items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="truncate text-xs font-medium text-ink" title={it.file.name}>{it.file.name}</div>
          <div className="text-[11px] text-ink-3">{CATEGORY_LABEL[it.meta.category]} · {bytes(it.file.size)}</div>
        </div>
        <Badge tone={stateTone(it.state)}>{it.state.toUpperCase()}</Badge>
      </div>
      <ProgressBar ratio={it.state === 'completed' ? 1 : p.ratio} tone={it.state === 'completed' ? 'good' : it.state === 'failed' ? 'crit' : it.state === 'offline' || it.state === 'retrying' ? 'warn' : 'accent'} active={active} />
      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-ink-3">
        <span className="num">
          {bytes(p.bytes)} / {bytes(it.file.size)} · chunks {it.done.size}/{it.totalChunks || '…'}
          {it.state === 'uploading' && it.bytesPerSecond > 0 && ` · ${bytes(it.bytesPerSecond)}/s`}
          {it.retries > 0 && ` · ${it.retries} retries`}
        </span>
        <span className="flex gap-1">
          {(it.state === 'uploading' || it.state === 'retrying') && <Button className="h-6 px-2" icon="wifiOff" onClick={() => mgr.dropNetwork(it.key)} title="Simulate a network drop">Drop link</Button>}
          {(it.state === 'uploading' || it.state === 'retrying' || it.state === 'starting') && <Button className="h-6 px-2" icon="pause" onClick={() => mgr.pause(it.key)}>Pause</Button>}
          {(it.state === 'paused' || it.state === 'failed') && <Button className="h-6 px-2" icon="play" onClick={() => mgr.resume(it.key)}>Resume</Button>}
          {(it.state === 'completed' || it.state === 'failed' || it.state === 'paused') && <Button className="h-6 px-2" variant="ghost" icon="x" onClick={() => mgr.remove(it.key)} aria-label="Remove" />}
        </span>
      </div>
      {it.message && <p className={cx('text-[11px]', it.state === 'offline' || it.state === 'retrying' ? 'text-warn' : 'text-ink-2')}>{it.message}</p>}
      {it.error && <ErrorNote>{it.error}</ErrorNote>}
      {it.fileView && (
        <div className="flex flex-wrap items-center gap-2 pt-1 text-[11px]">
          <StorageTag storage={it.fileView.storageBackend} />
          {it.fileView.encrypted && <Badge tone="accent" icon="lock">encrypted</Badge>}
          {it.fileView.traceId && <button type="button" className="text-accent hover:underline" onClick={() => setTraceOpen(true)}>timeline</button>}
          <CopySha sha={it.fileView.originalSha256} />
        </div>
      )}
      {it.fileView?.traceId && (
        <Modal open={traceOpen} onClose={() => setTraceOpen(false)} title={`Trace · ${it.file.name}`}>
          <TraceTimeline traceId={it.fileView.traceId} />
        </Modal>
      )}
    </li>
  )
}

function buildPageItems(current1Based: number, totalPages: number): (number | 'ellipsis')[] {
  if (totalPages <= 7) {
    return Array.from({ length: totalPages }, (_, i) => i + 1)
  }
  if (current1Based <= 4) {
    return [1, 2, 3, 4, 5, 'ellipsis', totalPages]
  }
  if (current1Based >= totalPages - 3) {
    return [1, 'ellipsis', totalPages - 4, totalPages - 3, totalPages - 2, totalPages - 1, totalPages]
  }
  return [1, 'ellipsis', current1Based - 1, current1Based, current1Based + 1, 'ellipsis', totalPages]
}

function FileBrowser({ priorityMode }: { priorityMode?: boolean }) {
  const [category, setCategory] = useState('')
  const [storage, setStorage] = useState('')
  const [region, setRegion] = useState('')
  const [status, setStatus] = useState('')
  const [q, setQ] = useState('')
  const [dateFilter, setDateFilter] = useState('')
  const [page, setPage] = useState(0)
  const [pageInput, setPageInput] = useState('')
  const [selected, setSelected] = useState<FileView | null>(null)
  const [verifyingId, setVerifyingId] = useState<string | null>(null)
  const [reconciling, setReconciling] = useState(false)
  const pageSize = 20
  const params = new URLSearchParams({ page: String(page), size: String(pageSize) })
  if (category) params.set('category', category)
  if (storage) params.set('storage', storage)
  if (region) params.set('region', region)
  if (status) params.set('status', status)
  if (q.trim()) params.set('q', q.trim())
  const files = usePoll<Page<FileView>>(`/api/v1/files?${params}`, 5000)
  const hasFailover = (files.data?.items ?? []).some((f) => f.failover)
  const stats = usePoll<{ matrix?: { category: string; storage: string; files: number }[] }>('/api/v1/files/stats', 5000)

  const matrixTotal = (stats.data?.matrix ?? [])
    .filter((r) => (category ? r.category === category : r.category !== 'METER_READINGS') && (!storage || r.storage === storage))
    .reduce((sum, r) => sum + Number(r.files || 0), 0)

  const computedTotalPages = files.data?.totalPages
    ? Math.max(1, files.data.totalPages)
    : !region && !status && !q.trim() && !dateFilter && matrixTotal > 0
      ? Math.max(page + 1, Math.ceil(matrixTotal / pageSize))
      : files.data?.hasMore
        ? Math.max(page + 2, Math.ceil(matrixTotal / pageSize) || page + 2)
        : page + 1

  const pageItems = buildPageItems(page + 1, computedTotalPages)

  const filteredItems = (files.data?.items ?? []).filter((f) => {
    if (!dateFilter) return true
    const localDate = new Date(f.createdAt).toLocaleDateString('en-CA')
    return localDate === dateFilter || f.createdAt.startsWith(dateFilter)
  })

  const jumpToPage = (e: React.FormEvent) => {
    e.preventDefault()
    const num = Number(pageInput)
    if (!Number.isFinite(num) || num < 1) return
    const target = Math.min(computedTotalPages, Math.max(1, Math.floor(num)))
    setPage(target - 1)
    setPageInput('')
  }

  const reset = (fn: (v: string) => void) => (e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement>) => { fn(e.target.value); setPage(0) }

  const reconcileNow = async () => {
    setReconciling(true)
    try {
      await api('/api/v1/files/reconcile', { method: 'POST' })
      files.refresh()
    } finally {
      setReconciling(false)
    }
  }

  const quickDownload = async (e: React.MouseEvent, f: FileView) => {
    e.stopPropagation()
    const t = await api<{ url: string }>(`/api/v1/files/${f.id}/download-ticket`, { method: 'POST' })
    window.open(t.url, '_blank', 'noopener')
  }

  const quickVerify = async (e: React.MouseEvent, f: FileView) => {
    e.stopPropagation()
    setVerifyingId(f.id)
    try {
      await api(`/api/v1/files/${f.id}/verify`, { method: 'POST' })
      files.refresh()
    } finally {
      setVerifyingId(null)
    }
  }

  const selectFilterClass = 'h-7 rounded-md border border-edge bg-page px-2.5 text-xs text-ink focus:border-accent focus:outline-none'

  return (
    <Card
      title={priorityMode ? 'Dispatch — Rapid Stored File Access' : 'Files'}
      info="Instant filter, download and integrity verification across S3, FTP and DB."
      pad={false}
      actions={
        <div className="flex items-center gap-2">
          {hasFailover && (
            <Button variant="ghost" icon="route" busy={reconciling} onClick={() => void reconcileNow()}>
              Reconcile failover
            </Button>
          )}
          <Button variant="ghost" icon="refresh" onClick={files.refresh}>Refresh</Button>
        </div>
      }
    >
      {files.error && <div className="p-4"><ErrorNote>{files.error}</ErrorNote></div>}
      <div className={cx('overflow-x-auto transition-opacity', files.loading && files.data && 'opacity-80')}>
        <table className="w-full min-w-[1100px]">
          <thead>
            <tr><Th>Name</Th><Th>Category</Th><Th right>Size</Th><Th>Storage</Th><Th>Region</Th><Th>Integrity</Th><Th>Uploaded</Th><Th right>Quick Actions</Th></tr>
            <tr className="bg-card-2">
              <FilterCell>
                <input type="text" className={cx(selectFilterClass, 'w-full placeholder:text-ink-3')} placeholder="Search file name…" value={q} onChange={reset(setQ)} aria-label="Search by file name" />
              </FilterCell>
              <FilterCell>
                <select className={cx(selectFilterClass, 'w-full')} value={category} onChange={reset(setCategory)} aria-label="Category">
                  <option value="">All</option>
                  {CATEGORIES.map((c) => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
                </select>
              </FilterCell>
              <FilterCell />
              <FilterCell>
                <select className={cx(selectFilterClass, 'w-full')} value={storage} onChange={reset(setStorage)} aria-label="Storage">
                  <option value="">Any</option>
                  {STORAGES.map((s) => <option key={s} value={s}>{s}</option>)}
                </select>
              </FilterCell>
              <FilterCell>
                <select className={cx(selectFilterClass, 'w-full')} value={region} onChange={reset(setRegion)} aria-label="Region">
                  <option value="">Any</option>
                  {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
                </select>
              </FilterCell>
              <FilterCell>
                <select className={cx(selectFilterClass, 'w-full')} value={status} onChange={reset(setStatus)} aria-label="Status">
                  <option value="">Any</option>
                  <option value="AVAILABLE">Available</option>
                  <option value="CORRUPTED">Corrupted</option>
                </select>
              </FilterCell>
              <FilterCell>
                <input type="date" className={cx(selectFilterClass, 'w-full')} value={dateFilter} onChange={reset(setDateFilter)} aria-label="Filter by date" title="Filter by upload date" />
              </FilterCell>
              <FilterCell right>
                {(q || dateFilter || category || storage || region || status) && (
                  <Button
                    variant="ghost"
                    className="h-7 px-2 text-[11px]"
                    onClick={() => {
                      setQ('')
                      setDateFilter('')
                      setCategory('')
                      setStorage('')
                      setRegion('')
                      setStatus('')
                      setPage(0)
                    }}
                  >
                    Clear
                  </Button>
                )}
              </FilterCell>
            </tr>
          </thead>
          <tbody>
            {filteredItems.map((f) => (
              <tr key={f.id} className="cursor-pointer hover:bg-card-2" onClick={() => setSelected(f)}>
                <Td className="max-w-[260px]">
                  <span className="flex items-center gap-1.5">
                    {f.encrypted && <Icon name="lock" size={12} className="shrink-0 text-accent" aria-label="encrypted" />}
                    <span className="truncate text-ink" title={f.originalName}>{f.originalName}</span>
                  </span>
                </Td>
                <Td><CategoryTag category={f.category} /></Td>
                <Td right>{bytes(f.sizeBytes)}</Td>
                <Td>
                  <span className="flex items-center gap-1.5">
                    <StorageTag storage={f.storageBackend} />
                    {f.failover && <Badge tone="warn" title={`Primary ${f.intendedStorage} was unavailable`}>failover</Badge>}
                  </span>
                </Td>
                <Td>{f.region ?? '—'}{f.severity ? <span className="text-ink-3"> · {f.severity}</span> : ''}</Td>
                <Td>
                  {f.status === 'CORRUPTED' ? <Badge tone="crit" icon="shieldAlert">corrupted</Badge>
                    : f.lastVerifyOk ? <Badge tone="good" icon="shieldCheck">verified</Badge>
                      : <span className="text-[11px] text-ink-3">not checked</span>}
                </Td>
                <Td><span className="num text-ink-2">{dateTime(f.createdAt)}</span></Td>
                <Td right>
                  <span className="inline-flex items-center gap-1">
                    <Button className="h-6 px-2 text-[11px]" icon="download" title="Download" aria-label="Download" onClick={(e) => void quickDownload(e, f)} />
                    <Button className="h-6 px-2 text-[11px]" icon="shieldCheck" busy={verifyingId === f.id} onClick={(e) => void quickVerify(e, f)}>
                      Verify
                    </Button>
                  </span>
                </Td>
              </tr>
            ))}
          </tbody>
        </table>
        {files.data && filteredItems.length === 0 && <div className="p-4"><Empty>No files match these filters.</Empty></div>}
      </div>
      <div className="flex flex-wrap items-center justify-between gap-3 border-t border-line px-4 py-3 text-xs text-ink-3 md:px-6">
        <span>
          Page <strong className="text-ink">{page + 1}</strong> of <strong className="text-ink">{computedTotalPages}</strong>
        </span>
        <div className="flex flex-wrap items-center gap-2">
          <form onSubmit={jumpToPage} className="mr-1 flex items-center gap-1.5">
            <span className="text-[11px] text-ink-3">Go to page:</span>
            <input
              type="number"
              min={1}
              max={computedTotalPages}
              placeholder={String(page + 1)}
              value={pageInput}
              onChange={(e) => setPageInput(e.target.value)}
              className="h-8 w-16 rounded-md border border-edge bg-page px-2 text-center text-xs text-ink num focus:border-accent focus:outline-none"
              aria-label="Go to page number"
            />
            <Button type="submit" className="h-8 px-2.5">Go</Button>
          </form>
          <Button disabled={page === 0} onClick={() => setPage((p) => Math.max(0, p - 1))}>Previous</Button>
          {pageItems.map((item, idx) =>
            item === 'ellipsis' ? (
              <span key={`el-${idx}`} className="px-1.5 text-ink-3 select-none">…</span>
            ) : (
              <button
                key={item}
                type="button"
                onClick={() => setPage(item - 1)}
                className={cx(
                  'inline-flex h-8 min-w-[2rem] items-center justify-center rounded-md border px-2.5 text-xs font-medium transition-colors num',
                  page + 1 === item
                    ? 'border-accent bg-accent text-accent-ink font-semibold'
                    : 'border-edge bg-card-2 text-ink-2 hover:bg-raise hover:text-ink'
                )}
              >
                {item}
              </button>
            )
          )}
          <Button disabled={!files.data?.hasMore && page + 1 >= computedTotalPages} onClick={() => setPage((p) => p + 1)}>Next</Button>
        </div>
      </div>
      <Modal open={selected !== null} onClose={() => setSelected(null)} title={selected?.originalName ?? ''} wide>
        {selected && <FileDetails file={selected} onChanged={() => files.refresh()} />}
      </Modal>
    </Card>
  )
}
