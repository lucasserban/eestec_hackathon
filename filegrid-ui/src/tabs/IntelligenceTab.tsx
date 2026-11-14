import { useState } from 'react'
import { api, errorMessage, isAdmin } from '../api'
import { usePoll } from '../hooks'
import type { Category, Storage } from '../types'
import { CATEGORIES, REGIONS, STORAGES } from '../types'
import { ms, num, pct } from '../format'
import { Badge, Button, Card, CategoryTag, Empty, ErrorNote, STORAGE_COLOR, StorageTag, Td, Th, cx } from '../components/ui'
import { ChartFrame, EntityBars, Legend, SeriesTable, TimeLines, type SeriesDef } from '../components/charts'
import { Icon } from '../components/icons'

interface MatrixCell {
  storage: Storage
  sizeClass: 'SMALL' | 'MEDIUM' | 'LARGE'
  operation: 'write' | 'read'
  samples: number
  errors: number
  errorRate: number
  p50Ms?: number
  p95Ms?: number
  p99Ms?: number
  throughputMBps?: number
  msPerMB?: number
  avgObjectBytes: number
}

interface Recommendation {
  category: Category
  sizeClass: string
  needs: string
  currentPrimary?: Storage
  recommended?: Storage
  suggestedFallback?: Storage
  ranking?: Storage[]
  evidence?: string[]
  confidence: string
  verdict: 'KEEP' | 'CHANGE' | 'INSUFFICIENT_DATA'
  explanation: string
}

type RegimeStats = Record<string, { count: number; errors: number; duplicatesBlocked: number; errorRate: number; p50Ms?: number; p95Ms?: number; p99Ms?: number; perSecond?: number; mbPerSecond?: number }>

interface Summary {
  generatedAt: string
  storageMatrix: MatrixCell[]
  recommendations: Recommendation[]
  peakComparison: {
    regimeSeconds: Record<string, number>
    regimes: Record<string, RegimeStats>
    failovers: Record<string, number>
    isolation: { category: Category; normalP95Ms?: number; stormP95Ms?: number; p95DeltaPct?: number; normalPerSecond?: number; stormPerSecond?: number; loadFactor?: number; normalErrorRate: number; stormErrorRate: number }[]
    insights: string[]
  }
  grid: {
    regions: { region: string; readings: number; meters: number; total_kwh: number; avg_kwh: number; avg_voltage: number; min_voltage: number; max_voltage: number; anomalies: number; undervoltage: number; overvoltage: number; consumption_spikes: number }[]
    faults: { region: string; severity: string; faults: number }[]
    faultsByRegion: Record<string, number>
    anomalyReasons: { region: string; reason: string; n: number }[]
    topMeters: { meter_id: string; region: string; readings: number; anomalies: number; undervoltage: number; min_voltage: number; avg_kwh: number }[]
    hourlyProfile: { region: string; hour: number; avg_kwh: number; readings: number }[]
    insights: string[]
  }
}

// Region colors: categorical slots 1–3 (validated all-pairs). Storages use slots 5–7.
const REGION_SERIES: SeriesDef[] = REGIONS.map((r, i) => ({ key: r, label: r, color: `var(--series-${i + 1})` }))

export function IntelligenceTab() {
  const summary = usePoll<Summary>('/api/v1/analytics/summary', 15000)
  const s = summary.data
  return (
    <div className={cx('space-y-7 md:space-y-10 transition-opacity', summary.loading && s && 'opacity-90')}>
      <div className="flex flex-wrap items-center gap-3">
        <h1 className="text-base font-semibold">Business & grid intelligence</h1>
        <span className="text-xs text-ink-3">Computed from the last 24 h of measured operations (live traffic + benchmarks) and the meter data itself.</span>
        <Button className="ml-auto" variant="ghost" icon="refresh" onClick={summary.refresh}>Recompute</Button>
      </div>
      {summary.error && <ErrorNote>{summary.error}</ErrorNote>}
      {!s ? <Empty>Computing…</Empty> : (
        <>
          <StorageSection s={s} onApplied={summary.refresh} />
          <PeakSection s={s} />
          <GridSection s={s} />
        </>
      )}
    </div>
  )
}

function SectionTitle({ n, title, question }: { n: number; title: string; question: string }) {
  return (
    <div className="flex items-baseline gap-3 border-b border-line pb-2">
      <span className="flex h-6 w-6 items-center justify-center rounded-full bg-accent/15 text-xs font-semibold text-accent">{n}</span>
      <div>
        <h2 className="text-sm font-semibold">{title}</h2>
        <p className="text-xs text-ink-3">{question}</p>
      </div>
    </div>
  )
}

function StorageSection({ s, onApplied }: { s: Summary; onApplied: () => void }) {
  const cell = (st: Storage, cls: string, op: string) => s.storageMatrix.find((c) => c.storage === st && c.sizeClass === cls && c.operation === op)
  const bars = (cls: string, metric: 'p95' | 'mbps') => STORAGES.map((st) => {
    const c = cell(st, cls, 'write')
    const value = c ? (metric === 'p95' ? c.p95Ms ?? null : c.throughputMBps ?? null) : null
    return { label: st, value, color: STORAGE_COLOR[st], note: c ? `${num(c.samples)} samples · errors ${pct(c.errorRate)}` : 'no samples' }
  })
  const storageLegend: SeriesDef[] = STORAGES.map((st) => ({ key: st, label: st, color: STORAGE_COLOR[st] }))
  const matrixTable = (
    <table className="w-full text-xs">
      <thead><tr><Th>Storage</Th><Th>Size</Th><Th>Op</Th><Th right>n</Th><Th right>p50</Th><Th right>p95</Th><Th right>MB/s</Th><Th right>Errors</Th></tr></thead>
      <tbody>{s.storageMatrix.map((c) => (
        <tr key={`${c.storage}${c.sizeClass}${c.operation}`}>
          <Td><StorageTag storage={c.storage} /></Td><Td>{c.sizeClass}</Td><Td>{c.operation}</Td><Td right>{num(c.samples)}</Td>
          <Td right>{ms(c.p50Ms)}</Td><Td right>{ms(c.p95Ms)}</Td><Td right>{num(c.throughputMBps, 1)}</Td><Td right>{pct(c.errorRate)}</Td>
        </tr>))}
      </tbody>
    </table>
  )

  return (
    <section className="space-y-4">
      <SectionTitle n={1} title="Which storage fits which data category — and why?" question="Measured latency per size class, throughput, error rates + architectural trade-offs." />
      <div className="flex flex-wrap items-center gap-4">
        <Legend series={storageLegend} kind="rect" />
        <span className="text-[11px] text-ink-3">SMALL &lt; 64 KB (meter readings) · MEDIUM &lt; 16 MB (faults, documents) · LARGE ≥ 16 MB (drone video)</span>
      </div>
      <div className="grid grid-cols-1 *:min-w-0 gap-4 md:grid-cols-3">
        <ChartFrame title="Small objects — p95 write" subtitle="Lower is better · meter readings" table={matrixTable}>
          <EntityBars rows={bars('SMALL', 'p95')} fmt={ms} />
        </ChartFrame>
        <ChartFrame title="Medium objects — p95 write" subtitle="Lower is better · fault records, PII documents" table={matrixTable}>
          <EntityBars rows={bars('MEDIUM', 'p95')} fmt={ms} />
        </ChartFrame>
        <ChartFrame title="Large objects — write throughput" subtitle="Higher is better · drone videos" table={matrixTable}>
          <EntityBars rows={bars('LARGE', 'mbps')} fmt={(v) => `${num(v, v < 10 ? 1 : 0)} MB/s`} />
        </ChartFrame>
      </div>
      <div className="grid grid-cols-1 *:min-w-0 gap-4 lg:grid-cols-2">
        {s.recommendations.map((r) => <RecommendationCard key={r.category} r={r} onApplied={onApplied} />)}
      </div>
    </section>
  )
}

function RecommendationCard({ r, onApplied }: { r: Recommendation; onApplied: () => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const apply = async () => {
    if (!r.recommended) return
    setBusy(true)
    setError(null)
    try {
      await api(`/api/v1/policies/${r.category}`, { method: 'PUT', json: { primaryStorage: r.recommended, fallbackStorage: r.suggestedFallback ?? STORAGES.find((x) => x !== r.recommended) } })
      onApplied()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <Card title={<CategoryTag category={r.category} />} subtitle={r.needs}
          actions={r.verdict === 'INSUFFICIENT_DATA' ? <Badge tone="warn">needs data</Badge>
            : <><Badge tone={r.verdict === 'KEEP' ? 'good' : 'warn'} icon={r.verdict === 'KEEP' ? 'check' : 'route'}>{r.verdict === 'KEEP' ? 'policy optimal' : 'change suggested'}</Badge><Badge>{r.confidence}</Badge></>}>
      <div className="space-y-3">
        {r.recommended && (
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="text-ink-3">Recommended</span>
            <StorageTag storage={r.recommended} />
            {r.suggestedFallback && <><span className="text-ink-3">fallback</span><StorageTag storage={r.suggestedFallback} /></>}
            <span className="text-ink-3">· current primary</span>
            {r.currentPrimary && <StorageTag storage={r.currentPrimary} />}
            {r.verdict === 'CHANGE' && isAdmin() && <Button className="ml-auto h-7" variant="primary" busy={busy} onClick={apply}>Apply in one click</Button>}
          </div>
        )}
        <p className="text-xs leading-relaxed text-ink-2">{r.explanation}</p>
        <ErrorNote>{error}</ErrorNote>
      </div>
    </Card>
  )
}

function PeakSection({ s }: { s: Summary }) {
  const p = s.peakComparison
  const normal = p.regimes.NORMAL ?? {}
  const storm = p.regimes.STORM ?? {}
  return (
    <section className="space-y-4">
      <SectionTitle n={2} title="How did the system behave on a storm day vs a normal day?" question="Each operation is tagged with the load regime active when it ran (simulator NORMAL vs STORM 10x)." />
      <Card title="Interpretation">
        <ul className="space-y-2">
          {p.insights.map((t, i) => (
            <li key={i} className="flex gap-2 text-xs leading-relaxed text-ink-2"><Icon name="activity" size={14} className="mt-0.5 shrink-0 text-accent" />{t}</li>
          ))}
        </ul>
      </Card>
      <Card title="Normal vs storm, per category" subtitle={`Regime time in the last 24 h: normal ${num((p.regimeSeconds.NORMAL ?? 0) / 60, 1)} min · storm ${num((p.regimeSeconds.STORM ?? 0) / 60, 1)} min · failovers ${p.failovers.NORMAL ?? 0} / ${p.failovers.STORM ?? 0}`} pad={false}>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[860px]">
            <thead>
              <tr><Th>Category</Th><Th right>Normal /s</Th><Th right>Storm /s</Th><Th right>Load ×</Th><Th right>Normal p95</Th><Th right>Storm p95</Th><Th right>Δ p95</Th><Th right>Normal err</Th><Th right>Storm err</Th><Th right>Dupes blocked</Th></tr>
            </thead>
            <tbody>
              {CATEGORIES.map((c) => {
                const n = normal[c]
                const st = storm[c]
                if (!n && !st) return null
                const delta = n?.p95Ms && st?.p95Ms ? (st.p95Ms - n.p95Ms) / n.p95Ms : null
                return (
                  <tr key={c}>
                    <Td><CategoryTag category={c} /></Td>
                    <Td right>{num(n?.perSecond, 2)}</Td>
                    <Td right>{num(st?.perSecond, 2)}</Td>
                    <Td right>{n?.perSecond && st?.perSecond ? `${num(st.perSecond / n.perSecond, 1)}×` : '—'}</Td>
                    <Td right>{ms(n?.p95Ms)}</Td>
                    <Td right>{ms(st?.p95Ms)}</Td>
                    <Td right className={delta !== null && delta > 0.25 ? 'text-warn' : ''}>{delta === null ? '—' : `${delta > 0 ? '+' : ''}${(delta * 100).toFixed(0)}%`}</Td>
                    <Td right>{pct(n?.errorRate, 2)}</Td>
                    <Td right className={(st?.errorRate ?? 0) > 0 ? 'text-[#ff8f8f]' : ''}>{pct(st?.errorRate, 2)}</Td>
                    <Td right>{num((n?.duplicatesBlocked ?? 0) + (st?.duplicatesBlocked ?? 0))}</Td>
                  </tr>
                )
              })}
            </tbody>
          </table>
          {Object.keys(normal).length + Object.keys(storm).length === 0 && <div className="p-4"><Empty>No live traffic recorded yet.</Empty></div>}
        </div>
      </Card>
    </section>
  )
}

function GridSection({ s }: { s: Summary }) {
  const g = s.grid
  const hourly = Array.from({ length: 24 }, (_, h) => {
    const row: Record<string, number> = { t: h }
    for (const r of g.hourlyProfile.filter((x) => x.hour === h)) row[r.region] = Number(r.avg_kwh)
    return row
  }).filter((r) => Object.keys(r).length > 1)
  const regionSeries = REGION_SERIES.filter((rs) => hourly.some((h) => h[rs.key] !== undefined))
  const severityOrder = ['CRITICAL', 'HIGH', 'MEDIUM', 'LOW']

  return (
    <section className="space-y-4">
      <SectionTitle n={3} title="What does the data say about the grid?" question="Consumption, anomalies and EN 50160 voltage violations from meter readings; fault hotspots from fault records." />
      <Card title="Interpretation">
        <ul className="space-y-2">
          {g.insights.map((t, i) => (
            <li key={i} className="flex gap-2 text-xs leading-relaxed text-ink-2"><Icon name="map" size={14} className="mt-0.5 shrink-0 text-accent" />{t}</li>
          ))}
        </ul>
      </Card>
      <div className="grid grid-cols-1 *:min-w-0 gap-4 lg:grid-cols-3">
        {REGIONS.map((region) => {
          const r = g.regions.find((x) => x.region === region)
          const faults = g.faultsByRegion[region] ?? 0
          const anomalyRate = r && r.readings ? r.anomalies / r.readings : 0
          return (
            <Card key={region} title={region} subtitle={r ? `${num(r.meters)} meters · ${num(r.readings)} readings (24 h)` : 'no readings yet'}>
              {r ? (
                <div className="grid grid-cols-2 gap-x-4 gap-y-3 text-xs">
                  <div><div className="text-[11px] text-ink-3">Energy</div><div className="text-base font-semibold">{num(Number(r.total_kwh), 0)} kWh</div></div>
                  <div><div className="text-[11px] text-ink-3">Anomaly rate</div><div className={cx('text-base font-semibold', anomalyRate > 0.02 && 'text-warn')}>{pct(anomalyRate, 2)}</div></div>
                  <div><div className="text-[11px] text-ink-3">Voltage avg / min</div><div className="num">{num(Number(r.avg_voltage), 1)} V / <span className={Number(r.min_voltage) < 207 ? 'text-warn' : ''}>{num(Number(r.min_voltage), 1)} V</span></div></div>
                  <div><div className="text-[11px] text-ink-3">&lt; 207 V · &gt; 253 V</div><div className="num">{num(r.undervoltage)} · {num(r.overvoltage)}</div></div>
                  <div><div className="text-[11px] text-ink-3">Statistical spikes (μ+3σ)</div><div className="num">{num(r.consumption_spikes)}</div></div>
                  <div><div className="text-[11px] text-ink-3">Fault records (7 d)</div><div className="num">{num(faults)}</div></div>
                </div>
              ) : <Empty>Start the simulator to stream readings.</Empty>}
            </Card>
          )
        })}
      </div>
      <div className="grid grid-cols-1 *:min-w-0 gap-4 xl:grid-cols-2">
        <ChartFrame title="Average consumption per 15-min interval by hour of day" subtitle="kWh · Europe/Bucharest local time"
                    legend={<Legend series={regionSeries} />}
                    table={<SeriesTable data={hourly} series={regionSeries} fmt={(v) => num(v, 3)} />}>
          <HourLines data={hourly} series={regionSeries} />
        </ChartFrame>
        <Card title="Fault hotspots (7 days)" subtitle="Fault records by region and severity" pad={false}>
          <div className="overflow-x-auto">
            <table className="w-full">
              <thead><tr><Th>Region</Th>{severityOrder.map((sv) => <Th key={sv} right>{sv}</Th>)}<Th right>Total</Th></tr></thead>
              <tbody>
                {REGIONS.map((region) => (
                  <tr key={region}>
                    <Td>{region}</Td>
                    {severityOrder.map((sv) => <Td key={sv} right>{num(g.faults.find((f) => f.region === region && f.severity === sv)?.faults ?? 0)}</Td>)}
                    <Td right className="font-semibold">{num(g.faultsByRegion[region] ?? 0)}</Td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="border-t border-line px-4 py-3">
            <h4 className="mb-2 text-[11px] uppercase tracking-wide text-ink-3">Meters to inspect first</h4>
            {g.topMeters.length === 0 ? <p className="text-xs text-ink-3">No anomalous meters yet.</p> : (
              <table className="w-full">
                <thead><tr><Th>Meter</Th><Th>Region</Th><Th right>Anomalies</Th><Th right>&lt; 207 V</Th><Th right>Min V</Th></tr></thead>
                <tbody>
                  {g.topMeters.slice(0, 6).map((m) => (
                    <tr key={m.meter_id}><Td mono>{m.meter_id}</Td><Td>{m.region}</Td><Td right>{num(m.anomalies)}</Td><Td right>{num(m.undervoltage)}</Td><Td right>{num(Number(m.min_voltage), 1)}</Td></tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        </Card>
      </div>
    </section>
  )
}

/** Hour-of-day profile reuses the time-series chart with an hour axis. */
function HourLines({ data, series }: { data: Record<string, number>[]; series: SeriesDef[] }) {
  // TimeLines expects epoch ms on t; map hours onto a synthetic day so ticks read 00:00…23:00.
  const base = new Date()
  base.setHours(0, 0, 0, 0)
  const mapped = data.map((d) => ({ ...d, t: base.getTime() + d.t * 3600_000 }))
  return <TimeLines data={mapped} series={series} fmt={(v) => num(v, 2)} height={250} yLabel="kWh per interval" />
}

