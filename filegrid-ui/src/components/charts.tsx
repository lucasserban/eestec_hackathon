// Chart wrappers following the dataviz rules: thin 2px lines, hairline solid
// grid, one y-axis, legend (line keys) for >= 2 series, crosshair tooltip that
// lists every series with values leading, and a table view for every chart.
import { useState, type ReactNode } from 'react'
import {
  Bar, BarChart, CartesianGrid, Cell, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from 'recharts'
import { cx } from './ui'

export interface SeriesDef {
  key: string
  label: string
  color: string
}

const AXIS = { stroke: '#363c46', fontSize: 11, fill: '#8a919c' }
const GRID = '#262b33'

function timeTick(v: number) {
  return new Date(v).toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit' })
}

export function Legend({ series, kind = 'line' }: { series: SeriesDef[]; kind?: 'line' | 'rect' }) {
  if (series.length < 2) return null
  return (
    <ul className="flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-ink-2">
      {series.map((s) => (
        <li key={s.key} className="inline-flex items-center gap-1.5">
          {kind === 'line'
            ? <span className="inline-block h-0.5 w-3.5 rounded" style={{ background: s.color }} />
            : <span className="inline-block h-2.5 w-2.5 rounded-sm" style={{ background: s.color }} />}
          {s.label}
        </li>
      ))}
    </ul>
  )
}

function SeriesTooltip({ active, payload, label, series, fmt, labelFmt }: {
  active?: boolean; payload?: { dataKey?: string | number; value?: number }[]; label?: number | string
  series: SeriesDef[]; fmt: (v: number) => string; labelFmt: (v: number | string) => string
}) {
  if (!active || !payload || payload.length === 0) return null
  const byKey = new Map(payload.map((p) => [String(p.dataKey), p.value]))
  return (
    <div className="min-w-40 rounded-md border border-edge bg-card px-3 py-2 text-xs shadow-xl">
      <div className="mb-1.5 text-[11px] text-ink-3">{labelFmt(label ?? '')}</div>
      <ul className="space-y-1">
        {series.map((s) => {
          const v = byKey.get(s.key)
          return (
            <li key={s.key} className="flex items-center justify-between gap-4">
              <span className="inline-flex items-center gap-1.5 text-ink-2">
                <span className="inline-block h-0.5 w-3 rounded" style={{ background: s.color }} />
                {s.label}
              </span>
              <span className="num font-semibold text-ink">{v === undefined || v === null ? '—' : fmt(v)}</span>
            </li>
          )
        })}
      </ul>
    </div>
  )
}

export function ChartFrame({ title, subtitle, legend, table, children, actions }: {
  title: ReactNode; subtitle?: ReactNode; legend?: ReactNode; table: ReactNode; children: ReactNode; actions?: ReactNode
}) {
  const [showTable, setShowTable] = useState(false)
  return (
    <section className="rounded-xl border border-line bg-card">
      <header className="flex flex-wrap items-start justify-between gap-2 px-4 pt-3">
        <div className="min-w-0">
          <h3 className="text-sm font-semibold">{title}</h3>
          {subtitle && <p className="mt-0.5 text-xs text-ink-3">{subtitle}</p>}
        </div>
        <div className="flex items-center gap-2">
          {actions}
          <button type="button" onClick={() => setShowTable((s) => !s)}
                  className="rounded px-2 py-1 text-[11px] text-ink-3 hover:bg-card-2 hover:text-ink">
            {showTable ? 'Chart' : 'Table'}
          </button>
        </div>
      </header>
      {legend && <div className="px-4 pt-2">{legend}</div>}
      <div className="px-2 pb-3 pt-2">{showTable ? <div className="max-h-72 overflow-auto px-2">{table}</div> : children}</div>
    </section>
  )
}

export function TimeLines({ data, series, fmt, height = 240, yLabel }: {
  data: Record<string, number>[]; series: SeriesDef[]; fmt: (v: number) => string; height?: number; yLabel?: string
}) {
  if (data.length === 0) {
    return <div className="flex items-center justify-center text-xs text-ink-3" style={{ height }}>No data in this window yet</div>
  }
  return (
    <div style={{ height }} aria-label={yLabel}>
      <ResponsiveContainer width="100%" height="100%">
        <LineChart data={data} margin={{ top: 8, right: 16, bottom: 0, left: 4 }}>
          <CartesianGrid vertical={false} stroke={GRID} />
          <XAxis dataKey="t" type="number" scale="time" domain={['dataMin', 'dataMax']} tickFormatter={timeTick}
                 tick={AXIS} stroke={AXIS.stroke} tickLine={false} minTickGap={40} />
          <YAxis tick={AXIS} stroke={AXIS.stroke} tickLine={false} axisLine={false} width={64} tickFormatter={(v: number) => fmt(v)} />
          <Tooltip
            cursor={{ stroke: '#8a919c', strokeWidth: 1 }}
            content={(p: object) => (
              <SeriesTooltip {...(p as Record<string, never>)} series={series} fmt={fmt}
                             labelFmt={(v) => new Date(Number(v)).toLocaleTimeString('en-GB')} />
            )}
          />
          {series.map((s) => (
            <Line key={s.key} type="monotone" dataKey={s.key} name={s.label} stroke={s.color} strokeWidth={2}
                  dot={false} activeDot={{ r: 4, strokeWidth: 2, stroke: '#161a20' }} connectNulls isAnimationActive={false} />
          ))}
        </LineChart>
      </ResponsiveContainer>
    </div>
  )
}

/** Bars of one measure across storages (one hue per entity, 2px gaps, rounded data-ends). */
export function EntityBars({ rows, fmt, height = 170 }: {
  rows: { label: string; value: number | null; color: string; note?: string }[]; fmt: (v: number) => string; height?: number
}) {
  const data = rows.map((r) => ({ ...r, v: r.value ?? 0 }))
  if (rows.every((r) => r.value === null)) {
    return <div className="flex items-center justify-center text-xs text-ink-3" style={{ height }}>No measurements yet</div>
  }
  return (
    <div style={{ height }}>
      <ResponsiveContainer width="100%" height="100%">
        <BarChart data={data} margin={{ top: 18, right: 8, bottom: 0, left: 4 }} barCategoryGap="22%">
          <CartesianGrid vertical={false} stroke={GRID} />
          <XAxis dataKey="label" tick={AXIS} stroke={AXIS.stroke} tickLine={false} />
          <YAxis tick={AXIS} stroke={AXIS.stroke} tickLine={false} axisLine={false} width={56} tickFormatter={(v: number) => fmt(v)} />
          <Tooltip
            cursor={{ fill: 'rgba(255,255,255,0.04)' }}
            content={(p: object) => {
              const pp = p as { active?: boolean; payload?: { payload: { label: string; value: number | null; note?: string } }[] }
              if (!pp.active || !pp.payload?.length) return null
              const r = pp.payload[0].payload
              return (
                <div className="rounded-md border border-edge bg-card px-3 py-2 text-xs shadow-xl">
                  <div className="num font-semibold text-ink">{r.value === null ? 'no data' : fmt(r.value)}</div>
                  <div className="text-ink-2">{r.label}</div>
                  {r.note && <div className="mt-1 text-[11px] text-ink-3">{r.note}</div>}
                </div>
              )
            }}
          />
          <Bar dataKey="v" radius={[4, 4, 0, 0]} isAnimationActive={false} label={{ position: 'top', fill: '#b4bac4', fontSize: 11, formatter: (v: unknown) => (typeof v === 'number' && v > 0 ? fmt(v) : '') }}>
            {data.map((d) => <Cell key={d.label} fill={d.color} stroke="#161a20" strokeWidth={2} />)}
          </Bar>
        </BarChart>
      </ResponsiveContainer>
    </div>
  )
}

/** Pivot long rows (t, series, value) into wide rows keyed by timestamp. */
export function pivot<T extends { t: string; series: string }>(rows: T[], value: (r: T) => number | undefined | null) {
  const map = new Map<number, Record<string, number>>()
  for (const r of rows) {
    const t = new Date(r.t).getTime()
    const v = value(r)
    if (v === undefined || v === null) continue
    const row = map.get(t) ?? { t }
    row[r.series] = v
    map.set(t, row)
  }
  return [...map.values()].sort((a, b) => a.t - b.t)
}

export function SeriesTable({ data, series, fmt }: { data: Record<string, number>[]; series: SeriesDef[]; fmt: (v: number) => string }) {
  return (
    <table className="w-full text-xs">
      <thead>
        <tr>
          <th className="border-b border-line py-1.5 text-left font-medium text-ink-3">Time</th>
          {series.map((s) => <th key={s.key} className="border-b border-line py-1.5 text-right font-medium text-ink-3">{s.label}</th>)}
        </tr>
      </thead>
      <tbody>
        {[...data].reverse().slice(0, 60).map((r) => (
          <tr key={r.t}>
            <td className="border-b border-line/60 py-1 text-ink-2">{new Date(r.t).toLocaleTimeString('en-GB')}</td>
            {series.map((s) => (
              <td key={s.key} className={cx('num border-b border-line/60 py-1 text-right', r[s.key] === undefined && 'text-ink-3')}>
                {r[s.key] === undefined ? '—' : fmt(r[s.key])}
              </td>
            ))}
          </tr>
        ))}
      </tbody>
    </table>
  )
}
