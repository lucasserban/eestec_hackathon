import { useState } from 'react'
import { api } from '../api'
import { ManualAlertModal } from '../App'
import { usePoll } from '../hooks'
import type { Alert, Category, MetricsRow, Overview, TimeseriesRow, TraceSummary } from '../types'
import { CATEGORIES, CATEGORY_LABEL, STORAGES } from '../types'
import { ago, bytes, dateTime, ms, num, pct } from '../format'
import { Badge, Button, Card, CATEGORY_COLOR, CategoryTag, Empty, ErrorNote, Modal, ProgressBar, STORAGE_COLOR, Segmented, Stat, Td, Th, cx, inputClass } from '../components/ui'
import { ChartFrame, Legend, SeriesTable, TimeLines, pivot, type SeriesDef } from '../components/charts'
import { TraceTimeline } from '../components/TraceTimeline'
import { Icon } from '../components/icons'

type Pctl = 'p50' | 'p95' | 'p99'

const CAT_SERIES: SeriesDef[] = CATEGORIES.map((c) => ({ key: c, label: CATEGORY_LABEL[c], color: CATEGORY_COLOR[c] }))
const STO_SERIES: SeriesDef[] = STORAGES.map((s) => ({ key: s, label: s, color: STORAGE_COLOR[s] }))

export function ObservabilityTab({ overview, onAlertTriggered }: { overview?: Overview; onAlertTriggered?: () => void }) {
  const [windowMin, setWindowMin] = useState('15')
  const [pctl, setPctl] = useState<Pctl>('p95')
  const bucket = Number(windowMin) <= 15 ? 10 : Number(windowMin) <= 60 ? 30 : Number(windowMin) <= 360 ? 120 : 600
  const summary = usePoll<MetricsRow[]>(`/api/v1/metrics/summary?windowMinutes=${windowMin}`, 5000, [windowMin])
  const ingestTs = usePoll<TimeseriesRow[]>(`/api/v1/metrics/timeseries?windowMinutes=${windowMin}&bucketSeconds=${bucket}&operation=ingest&groupBy=category`, 5000, [windowMin])
  const writeTs = usePoll<TimeseriesRow[]>(`/api/v1/metrics/timeseries?windowMinutes=${windowMin}&bucketSeconds=${bucket}&operation=write&groupBy=storage`, 5000, [windowMin])

  const rows = summary.data ?? []
  const ingest = rows.filter((r) => r.operation === 'ingest')
  const totalIngest = ingest.reduce((a, r) => a + r.total - r.duplicates, 0)
  const totalErrors = ingest.reduce((a, r) => a + r.errors, 0)
  const dups = ingest.reduce((a, r) => a + r.duplicates, 0)
  const written = rows.filter((r) => r.operation === 'write').reduce((a, r) => a + r.bytes, 0)

  const latData = pivot(ingestTs.data ?? [], (r) => r[pctl] ?? null)
  const rateData = pivot(ingestTs.data ?? [], (r) => r.perSecond)
  const stoData = pivot(writeTs.data ?? [], (r) => r[pctl] ?? null)
  const catSeries = CAT_SERIES.filter((s) => latData.some((d) => d[s.key] !== undefined) || rateData.some((d) => d[s.key] !== undefined))
  const stoSeries = STO_SERIES.filter((s) => stoData.some((d) => d[s.key] !== undefined))

  return (
    <div className="space-y-6 md:space-y-8">
      <div className="flex flex-wrap items-center gap-3">
        <Segmented value={windowMin} onChange={setWindowMin} options={[
          { value: '5', label: '5 min' }, { value: '15', label: '15 min' }, { value: '60', label: '1 h' },
          { value: '360', label: '6 h' }, { value: '1440', label: '24 h' }]} />
        <Segmented<Pctl> value={pctl} onChange={setPctl} options={[{ value: 'p50', label: 'p50' }, { value: 'p95', label: 'p95' }, { value: 'p99', label: 'p99' }]} />
        <span className="text-xs text-ink-3">Cluster-wide (all API replicas) · refreshed every 5 s</span>
        <a className="ml-auto inline-flex items-center gap-1 text-xs text-accent hover:underline" href="/grafana/" target="_blank" rel="noreferrer">
          Grafana dashboard <Icon name="external" size={12} />
        </a>
      </div>
      {summary.error && <ErrorNote>{summary.error}</ErrorNote>}

      <div className="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-6">
        <Stat label="Ingested" value={num(totalIngest)} hint={`${num(totalIngest / (Number(windowMin) * 60), 2)} files/s`} />
        <Stat label="Ingest errors" value={num(totalErrors)} tone={totalErrors > 0 ? 'crit' : 'good'} hint={pct(totalIngest + totalErrors ? totalErrors / (totalIngest + totalErrors) : 0, 2)} />
        <Stat label="Duplicates blocked" value={num(dups)} hint="idempotency ledger" />
        <Stat label="Written to storage" value={bytes(written)} hint={`${bytes(written / (Number(windowMin) * 60))}/s`} />
        <Stat label="Failovers (15 m)" value={num(overview?.headline?.failovers ?? 0)} tone={(overview?.headline?.failovers ?? 0) > 0 ? 'warn' : undefined} />
        <Stat label="Active alerts" value={num(overview?.activeAlerts.length ?? 0)} tone={(overview?.activeAlerts.length ?? 0) > 0 ? 'crit' : 'good'} />
      </div>

      <div className="grid grid-cols-1 *:min-w-0 gap-5 md:gap-6 xl:grid-cols-2">
        <ChartFrame title={`Ingest latency ${pctl} by category`} subtitle="Full path: receive → policy → encrypt → storage → metadata commit"
                    legend={<Legend series={catSeries} />} table={<SeriesTable data={latData} series={catSeries} fmt={ms} />}>
          <TimeLines data={latData} series={catSeries} fmt={ms} />
        </ChartFrame>
        <ChartFrame title="Throughput by category" subtitle="Files ingested per second"
                    legend={<Legend series={catSeries} />} table={<SeriesTable data={rateData} series={catSeries} fmt={(v) => num(v, 2)} />}>
          <TimeLines data={rateData} series={catSeries} fmt={(v) => `${num(v, v < 10 ? 1 : 0)}/s`} />
        </ChartFrame>
        <ChartFrame title={`Storage write latency ${pctl}`} subtitle="Raw backend I/O per storage (all categories)"
                    legend={<Legend series={stoSeries} />} table={<SeriesTable data={stoData} series={stoSeries} fmt={ms} />}>
          <TimeLines data={stoData} series={stoSeries} fmt={ms} />
        </ChartFrame>
        <Bulkheads overview={overview} />
      </div>

      <Card title="Latency, throughput & errors per category × storage" subtitle={`Last ${windowMin} min · p50/p95/p99 over successful operations`} pad={false}>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[900px]">
            <thead>
              <tr><Th>Operation</Th><Th>Category</Th><Th>Storage</Th><Th right>Count</Th><Th right>p50</Th><Th right>p95</Th><Th right>p99</Th><Th right>Files/s</Th><Th right>MB/s</Th><Th right>Errors</Th></tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={`${r.operation}-${r.category}-${r.storage}`}>
                  <Td><span className="font-mono text-[11px]">{r.operation}</span></Td>
                  <Td>{CATEGORIES.includes(r.category as Category) ? <CategoryTag category={r.category as Category} /> : <span className="text-ink-3">{r.category}</span>}</Td>
                  <Td>{r.storage === 'NONE' ? <span className="text-ink-3">—</span> : r.storage}</Td>
                  <Td right>{num(r.total)}</Td>
                  <Td right>{ms(r.p50)}</Td>
                  <Td right>{ms(r.p95)}</Td>
                  <Td right>{ms(r.p99)}</Td>
                  <Td right>{num(r.filesPerSecond, 2)}</Td>
                  <Td right>{num(r.mbPerSecond, 2)}</Td>
                  <Td right className={r.errors > 0 ? 'text-[#ff8f8f]' : ''}>{r.errors > 0 ? `${num(r.errors)} (${pct(r.errorRate)})` : '0'}</Td>
                </tr>
              ))}
            </tbody>
          </table>
          {rows.length === 0 && <div className="p-4"><Empty>No operations in this window. Start the simulator or upload a file.</Empty></div>}
        </div>
      </Card>

      <div className="grid grid-cols-1 *:min-w-0 gap-4 xl:grid-cols-[1fr_1.2fr]">
        <div id="alerts-section" className="[&>section]:h-full">
          <AlertsCard onAlertTriggered={onAlertTriggered} />
        </div>
        <TraceExplorer />
      </div>
    </div>
  )
}

function Bulkheads({ overview }: { overview?: Overview }) {
  const b = overview?.bulkheads
  return (
    <Card title="Bulkheads (this replica)" subtitle="One executor + queue per category — a storm only fills its own queue">
      {!b ? <Empty>Waiting for data…</Empty> : (
        <ul className="space-y-3">
          {CATEGORIES.map((c) => {
            const s = b[c]
            if (!s) return null
            const load = (s.active + s.queued) / Math.max(1, s.threads + s.queueCapacity)
            return (
              <li key={c} className="space-y-1">
                <div className="flex items-center justify-between gap-2 text-xs">
                  <span className="flex items-center gap-2"><CategoryTag category={c} /><span className="font-mono text-[11px] text-ink-3">{s.executor}</span></span>
                  <span className="num text-ink-2">{s.active}/{s.threads} busy · {s.queued} queued · {num(s.completed)} done{s.rejected > 0 && <span className="text-warn"> · {s.rejected} shed</span>}</span>
                </div>
                <ProgressBar ratio={load} tone={load > 0.8 ? 'crit' : load > 0.4 ? 'warn' : 'accent'} />
              </li>
            )
          })}
        </ul>
      )}
    </Card>
  )
}

function AlertsCard({ onAlertTriggered }: { onAlertTriggered?: () => void }) {
  const [active, setActive] = useState(true)
  const [manualOpen, setManualOpen] = useState(false)
  const alerts = usePoll<Alert[]>(`/api/v1/alerts?active=${active}&limit=50`, 4000, [active])
  return (
    <Card title="Business alerts" subtitle="Storage down · meter errors / duplicate spikes · fault p95 > 2 s · manual dispatch alerts"
          actions={
            <div className="flex grow items-center justify-between gap-2">
              <Button variant="primary" icon="alert" className="h-7 px-2.5 text-xs" onClick={() => setManualOpen(true)}>+ Manual Alert</Button>
              <Segmented size="sm" value={active ? 'active' : 'all'} onChange={(v) => setActive(v === 'active')} options={[{ value: 'active', label: 'Active' }, { value: 'all', label: 'History' }]} />
            </div>
          }>
      <ManualAlertModal open={manualOpen} onClose={() => setManualOpen(false)} onCreated={() => { alerts.refresh(); onAlertTriggered?.() }} />
      {(alerts.data ?? []).length === 0 ? <Empty>{active ? 'No active alerts — all business guarantees are being met.' : 'No alerts recorded.'}</Empty> : (
        <ul className="max-h-[460px] space-y-2 overflow-y-auto pr-1">
          {(alerts.data ?? []).map((a) => (
            <li key={a.id} className={cx('rounded-lg border p-3', a.resolvedAt ? 'border-line bg-card-2 opacity-70' : a.severity === 'CRITICAL' ? 'border-crit/50 bg-crit/8' : 'border-warn/40 bg-warn/6')}>
              <div className="flex flex-wrap items-center gap-2">
                <Badge tone={a.resolvedAt ? 'neutral' : a.severity === 'CRITICAL' ? 'crit' : 'warn'} icon={a.resolvedAt ? 'check' : 'alert'}>{a.resolvedAt ? 'RESOLVED' : a.severity}</Badge>
                <span className="text-xs font-medium text-ink">{a.title}</span>
                <span className="ml-auto text-[11px] text-ink-3">{a.occurrences > 1 && `×${a.occurrences} · `}{ago(a.lastSeen)}</span>
              </div>
              <p className="mt-1.5 text-xs text-ink-2">{a.message}</p>
              <div className="mt-2 flex flex-wrap items-center gap-2 text-[11px] text-ink-3">
                <span className="font-mono">{a.rule}</span>
                <span>first {dateTime(a.firstSeen)}</span>
                {a.acknowledgedBy && <span>ack by {a.acknowledgedBy}</span>}
                {!a.resolvedAt && (
                  <span className="ml-auto flex gap-1">
                    {!a.acknowledgedAt && <Button className="h-6 px-2" onClick={async () => { await api(`/api/v1/alerts/${a.id}/ack`, { method: 'POST' }); alerts.refresh() }}>Acknowledge</Button>}
                    <Button className="h-6 px-2" variant="ghost" onClick={async () => { await api(`/api/v1/alerts/${a.id}/resolve`, { method: 'POST' }); alerts.refresh() }}>Resolve</Button>
                  </span>
                )}
              </div>
            </li>
          ))}
        </ul>
      )}
    </Card>
  )
}

function TraceExplorer() {
  const [query, setQuery] = useState('')
  const [lookup, setLookup] = useState('')
  const [open, setOpen] = useState<string | null>(null)
  const recent = usePoll<TraceSummary[]>(`/api/v1/traces?limit=40${query ? `&q=${encodeURIComponent(query)}` : ''}`, 6000, [query])
  return (
    <Card title="Trace explorer" subtitle="Follow one operation from the gateway to the storage backend (X-Trace-Id)">
      <form className="mb-3 flex gap-2" onSubmit={(e) => { e.preventDefault(); if (lookup.trim()) setOpen(lookup.trim()) }}>
        <input className={inputClass} placeholder="Paste a trace id (from a response header, log line or file)…" value={lookup} onChange={(e) => setLookup(e.target.value)} />
        <Button type="submit" variant="primary" icon="trace">Show</Button>
      </form>
      <input className={cx(inputClass, 'mb-3')} placeholder="Filter recent traces (path, storage, file id…)" value={query} onChange={(e) => setQuery(e.target.value)} />
      {recent.error && <ErrorNote>{recent.error}</ErrorNote>}
      <ul className="max-h-[460px] space-y-2 overflow-y-auto pr-1">
        {(recent.data ?? []).map((t) => (
          <li key={t.traceId}>
            <button
              type="button"
              onClick={() => setOpen(t.traceId)}
              className={cx(
                'grid w-full grid-cols-[auto_1fr_auto] items-center gap-3 rounded-lg border p-3 text-left transition-colors',
                t.hasError
                  ? 'border-crit/50 bg-crit/8 hover:border-crit'
                  : 'border-line bg-card-2 hover:border-accent/50 hover:bg-raise'
              )}
            >
              <Badge tone={t.hasError ? 'crit' : 'neutral'}>{t.method ?? '—'}</Badge>
              <span className="min-w-0">
                <span className="block truncate font-mono text-xs text-ink">{t.path ?? t.traceId}</span>
                <span className="block font-mono text-[11px] text-ink-3">{t.traceId}</span>
              </span>
              <span className="num text-right text-xs text-ink-2">
                {ms(t.totalMs)}<br />
                <span className="text-[11px] text-ink-3">{ago(t.startedAt)}</span>
              </span>
            </button>
          </li>
        ))}
        {recent.data && recent.data.length === 0 && <li className="py-6 text-center text-xs text-ink-3">No traces yet.</li>}
      </ul>
      <Modal open={open !== null} onClose={() => setOpen(null)} title="Execution timeline" wide>
        {open && <TraceTimeline traceId={open} />}
      </Modal>
    </Card>
  )
}

