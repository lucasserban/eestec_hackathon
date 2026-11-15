import { useRef, useState, useSyncExternalStore } from 'react'
import { api, currentRole, currentUser } from '../api'
import { usePoll } from '../hooks'
import type { Category, FileView, Page } from '../types'
import { CATEGORY_LABEL, MANUAL_CATEGORIES, REGIONS, SEVERITIES, STORAGES, CATEGORIES } from '../types'
import { uploads, syntheticFile, type UploadItem } from '../uploader'
import { ago, bytes, dateTime } from '../format'
import { Badge, Button, Card, CATEGORY_COLOR, Drawer, Empty, ErrorNote, Field, Modal, PageHeader, ProgressBar, StorageTag, Toggle, cx, inputClass } from '../components/ui'
import { Icon, type IconName } from '../components/icons'
import { FileDetails } from '../components/FileDetails'
import { TraceTimeline } from '../components/TraceTimeline'

function useUploads() {
  useSyncExternalStore(uploads.subscribe, uploads.getVersion)
  return uploads
}

const CATEGORY_ICON: Record<Category, IconName> = {
  METER_READINGS: 'activity',
  FAULT_RECORDS: 'zap',
  CONNECTION_DOCS: 'lock',
  DRONE_VIDEOS: 'film',
}

const SEVERITY_DOT: Record<string, string> = {
  LOW: 'bg-ink-3',
  MEDIUM: 'bg-warn',
  HIGH: 'bg-serious',
  CRITICAL: 'bg-crit',
}

export function FilesTab({ openTasks = 0, onOpenTasks }: { openTasks?: number; onOpenTasks?: () => void } = {}) {
  const role = currentRole()
  if (role === 'FIELD') {
    return <FieldMobileView openTasks={openTasks} onOpenTasks={onOpenTasks} />
  }
  const isDispatch = role === 'DISPATCH'
  return (
    <div className="space-y-10">
      <PageHeader
        title={isDispatch ? 'Files' : 'Files & Upload'}
        subtitle="Find a file, check that it is intact, download it, or send a new one."
      />
      {isDispatch ? (
        <>
          <FileBrowser priorityMode />
          <UploadSection />
        </>
      ) : (
        <>
          <UploadSection />
          <FileBrowser />
        </>
      )}
    </div>
  )
}

/** Plain words for what an upload is doing right now. */
function friendlyState(it: UploadItem, ratio: number): { text: string; tone: 'accent' | 'good' | 'warn' | 'crit' | 'neutral' } {
  const pct = Math.round(ratio * 100)
  switch (it.state) {
    case 'starting': return { text: 'Getting ready…', tone: 'accent' }
    case 'uploading': return { text: `Sending… ${pct}%`, tone: 'accent' }
    case 'retrying': return { text: 'Weak signal — trying again', tone: 'warn' }
    case 'offline': return { text: 'No signal. It will continue by itself.', tone: 'warn' }
    case 'paused': return { text: `Paused at ${pct}%`, tone: 'neutral' }
    case 'assembling': return { text: 'Almost done — checking the file', tone: 'accent' }
    case 'completed': return { text: 'Sent and checked', tone: 'good' }
    case 'failed': return { text: 'Could not be sent', tone: 'crit' }
    default: return { text: it.state, tone: 'neutral' }
  }
}

/**
 * Made for field crews: one thing at a time, big touch targets, plain words.
 * Only Drone videos and Fault records can be sent from here.
 */
function FieldMobileView({ openTasks, onOpenTasks }: { openTasks: number; onOpenTasks?: () => void }) {
  const mgr = useUploads()
  const [category, setCategory] = useState<'FAULT_RECORDS' | 'DRONE_VIDEOS'>('DRONE_VIDEOS')
  const [region, setRegion] = useState<string>('Dobrogea')
  const [severity, setSeverity] = useState<string>('HIGH')
  const [reference, setReference] = useState('')
  const [showNote, setShowNote] = useState(false)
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

  const sending = mgr.items.filter((i) => i.state !== 'completed').length
  const tile = (value: 'DRONE_VIDEOS' | 'FAULT_RECORDS', icon: IconName, title: string, text: string) => (
    <button
      type="button"
      onClick={() => setCategory(value)}
      aria-pressed={category === value}
      className={cx('flex flex-col items-start gap-3 rounded-3xl p-5 text-left transition-all active:scale-[0.985]',
        category === value ? 'bg-accent/15 ring-2 ring-accent' : 'bg-white/[0.04] ring-1 ring-white/10 hover:bg-white/[0.07]')}
    >
      <span className={cx('flex h-12 w-12 items-center justify-center rounded-2xl', category === value ? 'bg-accent text-accent-ink' : 'bg-white/[0.08] text-ink-2')}>
        <Icon name={icon} size={24} />
      </span>
      <span>
        <span className="block text-lg font-semibold leading-tight">{title}</span>
        <span className="mt-1 block text-sm leading-snug text-ink-3">{text}</span>
      </span>
    </button>
  )

  const step = (n: number, label: string) => (
    <div className="mb-3 flex items-center gap-3">
      <span className="flex h-7 w-7 items-center justify-center rounded-full bg-white/10 text-sm font-semibold text-ink">{n}</span>
      <h2 className="text-lg font-semibold tracking-tight">{label}</h2>
    </div>
  )

  return (
    <div className="mx-auto max-w-xl space-y-9">
      <div className="fg-rise space-y-4">
        <div>
          <p className="text-sm text-ink-3">Hi, {currentUser()}</p>
          <h1 className="text-3xl font-semibold tracking-tight">Send a file</h1>
        </div>
        {openTasks > 0 && onOpenTasks && (
          <button type="button" onClick={onOpenTasks}
                  className="flex w-full items-center gap-4 rounded-2xl bg-accent/15 px-4 py-4 text-left ring-1 ring-accent/40 transition-colors hover:bg-accent/20">
            <span className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-accent text-accent-ink"><Icon name="clipboard" size={22} /></span>
            <span className="min-w-0 flex-1">
              <span className="block text-base font-semibold">{openTasks === 1 ? '1 task is waiting for you' : `${openTasks} tasks are waiting for you`}</span>
              <span className="block text-sm text-ink-2">Tap to see what dispatch needs</span>
            </span>
            <Icon name="chevronRight" size={20} className="text-accent-strong" />
          </button>
        )}
      </div>

      <section>
        {step(1, 'What are you sending?')}
        <div className="grid grid-cols-2 gap-3">
          {tile('DRONE_VIDEOS', 'film', 'Drone video', 'Inspection of a power line')}
          {tile('FAULT_RECORDS', 'zap', 'Fault record', 'From a substation or relay')}
        </div>
      </section>

      <section>
        {step(2, 'Where was it recorded?')}
        <div className="grid grid-cols-3 gap-2.5">
          {REGIONS.map((r) => (
            <button
              key={r}
              type="button"
              onClick={() => setRegion(r)}
              aria-pressed={region === r}
              className={cx('rounded-2xl py-4 text-base font-medium transition-colors active:scale-[0.985]',
                region === r ? 'bg-accent/15 text-ink ring-2 ring-accent' : 'bg-white/[0.04] text-ink-2 ring-1 ring-white/10')}
            >
              {r}
            </button>
          ))}
        </div>
      </section>

      {category === 'FAULT_RECORDS' && (
        <section className="fg-rise">
          {step(3, 'How serious is it?')}
          <div className="grid grid-cols-2 gap-2.5">
            {SEVERITIES.map((s) => (
              <button
                key={s}
                type="button"
                onClick={() => setSeverity(s)}
                aria-pressed={severity === s}
                className={cx('flex items-center gap-3 rounded-2xl px-4 py-4 text-base font-medium transition-colors active:scale-[0.985]',
                  severity === s ? (s === 'CRITICAL' ? 'bg-crit/15 ring-2 ring-crit' : 'bg-accent/15 ring-2 ring-accent') : 'bg-white/[0.04] text-ink-2 ring-1 ring-white/10')}
              >
                <span className={cx('h-3 w-3 rounded-full', SEVERITY_DOT[s])} />
                {s === 'LOW' ? 'Low' : s === 'MEDIUM' ? 'Medium' : s === 'HIGH' ? 'High' : 'Critical'}
              </button>
            ))}
          </div>
        </section>
      )}

      <section className="space-y-3">
        {showNote ? (
          <Field label="Station, pole or mission number (optional)">
            <input
              className={cx(inputClass, 'h-12 text-base')}
              placeholder={category === 'DRONE_VIDEOS' ? 'e.g. LEA-110KV-DOB-ST42' : 'e.g. ST-DOB-042'}
              value={reference}
              onChange={(e) => setReference(e.target.value)}
              autoFocus
            />
          </Field>
        ) : (
          <button type="button" onClick={() => setShowNote(true)} className="inline-flex items-center gap-2 text-base text-accent-strong">
            <Icon name="plus" size={18} /> Add a station or mission number
          </button>
        )}
        <Button variant="primary" size="xl" icon="upload" className="w-full" onClick={() => fileInput.current?.click()}>
          {category === 'DRONE_VIDEOS' ? 'Choose a video' : 'Choose a file'}
        </Button>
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
            <Button size="lg" icon="camera" className="w-full" onClick={() => cameraInput.current?.click()}>Record with the camera</Button>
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
        <p className="text-center text-sm leading-relaxed text-ink-3">Big files are sent in pieces. If your signal drops, sending continues on its own. You do not need to start over.</p>
      </section>

      {mgr.items.length > 0 && (
        <section className="fg-rise">
          <div className="mb-3 flex items-baseline justify-between">
            <h2 className="text-lg font-semibold tracking-tight">{sending > 0 ? 'Sending now' : 'Sent'}</h2>
            {sending > 0 && <span className="text-sm text-ink-3">Keep this page open</span>}
          </div>
          <TransferList />
        </section>
      )}

      <details className="group rounded-2xl text-sm text-ink-3">
        <summary className="cursor-pointer list-none px-1 py-2 hover:text-ink-2">
          <span className="inline-flex items-center gap-2"><Icon name="chevronRight" size={14} className="transition-transform group-open:rotate-90" /> Demo shortcuts</span>
        </summary>
        <div className="space-y-4 pt-3">
          <div className="grid grid-cols-2 gap-2.5">
            <Button size="lg" icon="zap" onClick={() => mgr.add(syntheticFile('fault', 4), { ...meta(), category: 'FAULT_RECORDS', severity })}>Fault record (4 MB)</Button>
            <Button size="lg" icon="film" onClick={() => mgr.add(syntheticFile('drone', 128), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}>Drone video (128 MB)</Button>
          </div>
          <Toggle checked={mgr.flaky} onChange={(v) => mgr.setFlaky(v)} label="Pretend the signal is weak (a third of the pieces fail)" />
        </div>
      </details>
    </div>
  )
}

/** Dispatcher and admin: a calm drop zone with the few choices that matter. */
function UploadSection() {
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
  const sending = mgr.items.filter((i) => i.state !== 'completed').length

  return (
    <section className="space-y-5">
      <Card
        title="Send a new file"
        info="Big files are sent in 5 MB pieces, each one checked on arrival. If the connection drops, sending resumes where it stopped."
        pad={false}
      >
        <div
          onDragOver={(e) => { e.preventDefault(); setDrag(true) }}
          onDragLeave={() => setDrag(false)}
          onDrop={(e) => { e.preventDefault(); setDrag(false); addFiles(e.dataTransfer.files) }}
          className={cx('rounded-3xl border border-dashed p-6 transition-colors md:p-8', drag ? 'border-accent bg-accent/10' : 'border-white/15 bg-white/[0.025]')}
        >
          <div className="flex flex-col items-center gap-4 text-center md:flex-row md:text-left">
            <span className="flex h-14 w-14 shrink-0 items-center justify-center rounded-2xl bg-accent/15 text-accent-strong"><Icon name="upload" size={26} /></span>
            <div className="flex-1">
              <p className="text-lg font-semibold tracking-tight">Drop files here</p>
              <p className="text-sm text-ink-3">or pick them from your computer. Choose what they are first, so they are stored in the right place.</p>
            </div>
            <Button variant="primary" size="lg" icon="upload" onClick={() => input.current?.click()}>Choose files</Button>
            <input ref={input} type="file" multiple className="hidden" onChange={(e) => { if (e.target.files) addFiles(e.target.files); e.target.value = '' }} />
          </div>
          <div className="mt-6 grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <Field label="What is it?">
              <select className={inputClass} value={category} onChange={(e) => setCategory(e.target.value as Category)}>
                {MANUAL_CATEGORIES.map((c) => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
              </select>
            </Field>
            <Field label="Region">
              <select className={inputClass} value={region} onChange={(e) => setRegion(e.target.value)}>
                {category !== 'FAULT_RECORDS' && <option value="">Not specified</option>}
                {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
              </select>
            </Field>
            {category === 'FAULT_RECORDS' ? (
              <Field label="How serious?">
                <select className={inputClass} value={severity} onChange={(e) => setSeverity(e.target.value)}>
                  {SEVERITIES.map((s) => <option key={s} value={s}>{s.charAt(0) + s.slice(1).toLowerCase()}</option>)}
                </select>
              </Field>
            ) : <div className="hidden lg:block" />}
            <Field label={category === 'CONNECTION_DOCS' ? 'Request number (optional)' : 'Incident or mission (optional)'}>
              <input className={inputClass} value={reference} onChange={(e) => setReference(e.target.value)} />
            </Field>
          </div>
          {category === 'CONNECTION_DOCS' && (
            <p className="mt-4 flex items-start gap-2.5 text-sm text-ink-2">
              <Icon name="lock" size={16} className="mt-0.5 shrink-0 text-accent-strong" />
              This contains personal data. It is encrypted before it is stored, and every upload, download and check is recorded.
            </p>
          )}
        </div>
        <details className="group mt-3 text-sm text-ink-3">
          <summary className="cursor-pointer list-none px-1 py-1.5 hover:text-ink-2">
            <span className="inline-flex items-center gap-2"><Icon name="chevronRight" size={14} className="transition-transform group-open:rotate-90" /> Demo shortcuts</span>
          </summary>
          <div className="flex flex-wrap items-center gap-2.5 pt-3">
            <Button onClick={() => mgr.add(syntheticFile('fault', 4), { ...meta(), category: 'FAULT_RECORDS', region: region || 'Dobrogea', severity })}>Fault 4 MB</Button>
            <Button onClick={() => mgr.add(syntheticFile('doc', 2), { ...meta(), category: 'CONNECTION_DOCS', severity: undefined })}>PII doc 2 MB</Button>
            <Button onClick={() => mgr.add(syntheticFile('drone', 128), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}>Drone 128 MB</Button>
            <Button onClick={() => mgr.add(syntheticFile('drone', 512), { ...meta(), category: 'DRONE_VIDEOS', severity: undefined })}>Drone 512 MB</Button>
            <span className="mx-1 h-5 w-px bg-white/10" />
            <Toggle checked={mgr.flaky} onChange={(v) => mgr.setFlaky(v)} label="Unstable field link" info="Randomly kills 30% of the pieces being sent." />
          </div>
        </details>
      </Card>

      {mgr.items.length > 0 && (
        <Card title="Transfers" subtitle={sending > 0 ? `${sending} in progress` : 'All sent'}>
          <TransferList />
        </Card>
      )}
    </section>
  )
}

function TransferList() {
  const mgr = useUploads()
  return (
    <ul className="divide-y divide-white/[0.06]">
      {mgr.items.map((it) => <UploadRow key={it.key} it={it} />)}
    </ul>
  )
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
  const [details, setDetails] = useState(false)
  const p = mgr.progress(it)
  const ratio = it.state === 'completed' ? 1 : p.ratio
  const active = ['uploading', 'retrying', 'starting', 'assembling'].includes(it.state)
  const st = friendlyState(it, ratio)
  const color = st.tone === 'good' ? 'text-[#6fe0a3]' : st.tone === 'crit' ? 'text-[#ff8f8f]' : st.tone === 'warn' ? 'text-warn' : st.tone === 'accent' ? 'text-accent-strong' : 'text-ink-3'
  return (
    <li className="space-y-3 py-4">
      <div className="flex items-start gap-3.5">
        <span className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-white/[0.06]" style={{ color: CATEGORY_COLOR[it.meta.category] }}>
          <Icon name={CATEGORY_ICON[it.meta.category]} size={20} />
        </span>
        <div className="min-w-0 flex-1">
          <div className="truncate text-base font-medium" title={it.file.name}>{it.file.name}</div>
          <div className="text-sm text-ink-3">{CATEGORY_LABEL[it.meta.category]} · {bytes(it.file.size)}{it.meta.region ? ` · ${it.meta.region}` : ''}</div>
        </div>
        <div className="flex shrink-0 items-center gap-1">
          {(it.state === 'uploading' || it.state === 'retrying' || it.state === 'starting') && <Button variant="ghost" icon="pause" onClick={() => mgr.pause(it.key)}>Pause</Button>}
          {(it.state === 'paused' || it.state === 'failed') && <Button variant="primary" icon="play" onClick={() => mgr.resume(it.key)}>{it.state === 'failed' ? 'Try again' : 'Resume'}</Button>}
          {(it.state === 'completed' || it.state === 'failed' || it.state === 'paused') && <Button variant="ghost" icon="x" onClick={() => mgr.remove(it.key)} aria-label="Remove" />}
        </div>
      </div>
      {it.state !== 'completed' && <ProgressBar ratio={ratio} tone={it.state === 'failed' ? 'crit' : it.state === 'offline' || it.state === 'retrying' ? 'warn' : 'accent'} active={active} />}
      <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
        <span className={cx('inline-flex items-center gap-2 font-medium', color)}>
          {it.state === 'completed' && <Icon name="checkCircle" size={16} />}
          {st.text}
        </span>
        <button type="button" className="text-xs text-ink-3 hover:text-ink-2" onClick={() => setDetails((d) => !d)}>{details ? 'Hide details' : 'Details'}</button>
      </div>
      {it.error && <ErrorNote>{it.error}</ErrorNote>}
      {details && (
        <div className="space-y-2 rounded-xl bg-white/[0.04] p-3.5 text-xs text-ink-3">
          <div className="num">
            {bytes(p.bytes)} of {bytes(it.file.size)} · piece {it.done.size} of {it.totalChunks || '…'}
            {it.state === 'uploading' && it.bytesPerSecond > 0 && ` · ${bytes(it.bytesPerSecond)}/s`}
            {it.retries > 0 && ` · ${it.retries} retries`}
          </div>
          {it.message && <div className={it.state === 'offline' || it.state === 'retrying' ? 'text-warn' : 'text-ink-2'}>{it.message}</div>}
          {it.fileView && (
            <div className="flex flex-wrap items-center gap-3">
              <StorageTag storage={it.fileView.storageBackend} />
              {it.fileView.encrypted && <Badge tone="accent" icon="lock">encrypted</Badge>}
              {it.fileView.traceId && <button type="button" className="text-accent-strong hover:underline" onClick={() => setTraceOpen(true)}>timeline</button>}
              <CopySha sha={it.fileView.originalSha256} />
            </div>
          )}
          {(it.state === 'uploading' || it.state === 'retrying') && (
            <Button size="sm" icon="wifiOff" onClick={() => mgr.dropNetwork(it.key)} title="Simulate a network drop">Simulate a dropped signal</Button>
          )}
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

const ROW_GRID = 'md:grid md:grid-cols-[minmax(0,2.6fr)_5rem_minmax(0,1.3fr)_minmax(0,1.2fr)_minmax(0,1.1fr)_auto] md:items-center md:gap-4'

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

  const chip = 'h-10 rounded-full border border-white/10 bg-white/[0.04] px-4 text-sm text-ink focus:border-accent/70 focus:outline-none'
  const anyFilter = Boolean(q || dateFilter || category || storage || region || status)
  const problemsOnly = status === 'CORRUPTED'

  return (
    <Card
      title={priorityMode ? 'Stored files' : 'Stored files'}
      info="Filter, download and check files stored on S3, FTP and the database."
      actions={
        <>
          {hasFailover && (
            <Button variant="ghost" icon="route" busy={reconciling} onClick={() => void reconcileNow()} title="Move files that landed on a backup storage back to where they belong">
              Move back from backup
            </Button>
          )}
          <Button variant="ghost" icon="refresh" onClick={files.refresh}>Refresh</Button>
        </>
      }
      pad={false}
    >
      <div className="mb-5 flex flex-wrap items-center gap-2.5">
        <div className="relative min-w-[14rem] flex-1 sm:max-w-sm">
          <Icon name="search" size={16} className="pointer-events-none absolute left-4 top-1/2 -translate-y-1/2 text-ink-3" />
          <input
            type="text"
            className={cx(chip, 'w-full pl-10 placeholder:text-ink-3')}
            placeholder="Search by file name"
            value={q}
            onChange={reset(setQ)}
            aria-label="Search by file name"
          />
        </div>
        <select className={chip} value={category} onChange={reset(setCategory)} aria-label="Type of file">
          <option value="">Any type</option>
          {CATEGORIES.filter((c) => c !== 'METER_READINGS').map((c) => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
        </select>
        <select className={chip} value={region} onChange={reset(setRegion)} aria-label="Region">
          <option value="">Any region</option>
          {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
        </select>
        <select className={chip} value={storage} onChange={reset(setStorage)} aria-label="Stored on">
          <option value="">Stored anywhere</option>
          {STORAGES.map((s) => <option key={s} value={s}>{s}</option>)}
        </select>
        <input type="date" className={chip} value={dateFilter} onChange={reset(setDateFilter)} aria-label="Filter by date" title="Show files uploaded on this day" />
        <button
          type="button"
          onClick={() => { setStatus(problemsOnly ? '' : 'CORRUPTED'); setPage(0) }}
          aria-pressed={problemsOnly}
          className={cx('inline-flex h-10 items-center gap-2 rounded-full px-4 text-sm transition-colors', problemsOnly ? 'bg-crit/20 text-[#ff8f8f] ring-1 ring-crit/50' : 'border border-white/10 bg-white/[0.04] text-ink-2 hover:text-ink')}
        >
          <Icon name="shieldAlert" size={15} /> Problem files only
        </button>
        {anyFilter && (
          <Button variant="ghost" onClick={() => { setQ(''); setDateFilter(''); setCategory(''); setStorage(''); setRegion(''); setStatus(''); setPage(0) }}>
            Clear filters
          </Button>
        )}
      </div>

      {files.error && <ErrorNote>{files.error}</ErrorNote>}

      <div className={cx('transition-opacity', files.loading && files.data && 'opacity-80')}>
        <div className={cx('hidden border-b border-white/[0.07] pb-2.5 text-xs font-medium text-ink-3', ROW_GRID)}>
          <span>File</span>
          <span className="text-right">Size</span>
          <span>Stored on</span>
          <span>Status</span>
          <span>Added</span>
          <span className="w-[11.5rem] text-right">Actions</span>
        </div>
        <ul>
          {filteredItems.map((f) => (
            <li key={f.id}>
              <div
                role="button"
                tabIndex={0}
                onClick={() => setSelected(f)}
                onKeyDown={(e) => { if (e.key === 'Enter') setSelected(f) }}
                className={cx('group cursor-pointer border-b border-white/[0.05] py-4 transition-colors hover:bg-white/[0.03]', ROW_GRID)}
              >
                <div className="flex min-w-0 items-center gap-3.5">
                  <span className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-white/[0.06]" style={{ color: CATEGORY_COLOR[f.category] }}>
                    <Icon name={CATEGORY_ICON[f.category]} size={20} />
                  </span>
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5">
                      {f.encrypted && <Icon name="lock" size={13} className="shrink-0 text-accent-strong" aria-label="encrypted" />}
                      <span className="truncate text-[15px] font-medium" title={f.originalName}>{f.originalName}</span>
                    </div>
                    <div className="truncate text-sm text-ink-3">
                      {CATEGORY_LABEL[f.category]}{f.region ? ` · ${f.region}` : ''}{f.severity ? ` · ${f.severity.charAt(0) + f.severity.slice(1).toLowerCase()}` : ''}
                    </div>
                  </div>
                </div>
                <div className="num mt-2 text-sm text-ink-2 md:mt-0 md:text-right">{bytes(f.sizeBytes)}</div>
                <div className="mt-1 flex flex-wrap items-center gap-2 md:mt-0">
                  <StorageTag storage={f.storageBackend} />
                  {f.failover && <Badge tone="warn" title={`The usual place (${f.intendedStorage}) was unavailable, so this is on a backup storage`}>on backup</Badge>}
                </div>
                <div className="mt-1 md:mt-0">
                  {f.status === 'CORRUPTED' ? <Badge tone="crit" icon="shieldAlert">Problem found</Badge>
                    : f.lastVerifyOk ? <Badge tone="good" icon="shieldCheck">Checked</Badge>
                      : <span className="text-sm text-ink-3">Not checked yet</span>}
                </div>
                <div className="mt-1 text-sm text-ink-3 md:mt-0" title={dateTime(f.createdAt)}>{ago(f.createdAt)}</div>
                <div className="mt-3 flex items-center gap-2 md:mt-0 md:w-[11.5rem] md:justify-end">
                  <Button icon="download" title="Download" aria-label="Download" onClick={(e) => void quickDownload(e, f)}>Download</Button>
                  <Button icon="shieldCheck" busy={verifyingId === f.id} title="Check that the file is intact" onClick={(e) => void quickVerify(e, f)}>Check</Button>
                </div>
              </div>
            </li>
          ))}
        </ul>
        {files.data && filteredItems.length === 0 && (
          <Empty icon="search">{anyFilter ? 'No files match these filters. Try clearing one of them.' : 'No files yet. Send the first one with the box above.'}</Empty>
        )}
      </div>

      <div className="mt-6 flex flex-wrap items-center justify-between gap-3 text-sm text-ink-3">
        <span>Page <strong className="text-ink">{page + 1}</strong> of <strong className="text-ink">{computedTotalPages}</strong></span>
        <div className="flex flex-wrap items-center gap-2">
          <Button icon="chevronLeft" disabled={page === 0} onClick={() => setPage((p) => Math.max(0, p - 1))} aria-label="Previous page" />
          {pageItems.map((item, idx) =>
            item === 'ellipsis' ? (
              <span key={`el-${idx}`} className="px-1 text-ink-3 select-none">…</span>
            ) : (
              <button
                key={item}
                type="button"
                onClick={() => setPage(item - 1)}
                className={cx('num inline-flex h-9 min-w-[2.25rem] items-center justify-center rounded-xl px-2.5 text-sm font-medium transition-colors',
                  page + 1 === item ? 'bg-accent text-accent-ink' : 'bg-white/[0.05] text-ink-2 hover:bg-white/[0.1] hover:text-ink')}
              >
                {item}
              </button>
            )
          )}
          <Button icon="chevronRight" disabled={!files.data?.hasMore && page + 1 >= computedTotalPages} onClick={() => setPage((p) => p + 1)} aria-label="Next page" />
          <form onSubmit={jumpToPage} className="ml-2 flex items-center gap-1.5">
            <input
              type="number"
              min={1}
              max={computedTotalPages}
              placeholder="Page"
              value={pageInput}
              onChange={(e) => setPageInput(e.target.value)}
              className="num h-9 w-16 rounded-xl border border-white/10 bg-white/[0.04] px-2 text-center text-sm text-ink focus:border-accent/70 focus:outline-none"
              aria-label="Go to page number"
            />
          </form>
        </div>
      </div>

      <Drawer
        open={selected !== null}
        onClose={() => setSelected(null)}
        title={selected?.originalName ?? ''}
        subtitle={selected ? `${CATEGORY_LABEL[selected.category]} · ${bytes(selected.sizeBytes)} · added ${ago(selected.createdAt)} by ${selected.uploadedBy}` : undefined}
        width="max-w-2xl"
      >
        {selected && <FileDetails file={selected} onChanged={() => files.refresh()} />}
      </Drawer>
    </Card>
  )
}
