import { useEffect, useState } from 'react'
import { api, errorMessage } from '../api'
import { usePoll } from '../hooks'
import type { Category, Overview, Policy, Storage } from '../types'
import { CATEGORIES, CATEGORY_LABEL, STORAGES } from '../types'
import { ago, dateTime } from '../format'
import { Badge, Button, Card, CategoryTag, ErrorNote, Field, HealthPill, Segmented, Td, Th, Toggle, inputClass } from '../components/ui'
import { Icon } from '../components/icons'

interface Recommendation {
  category: Category
  recommended?: Storage
  suggestedFallback?: Storage
  verdict: string
  confidence: string
}

const GUARANTEE: Record<Category, string> = {
  METER_READINGS: 'Zero loss, zero duplication (idempotency ledger)',
  FAULT_RECORDS: 'Immediately available — dedicated fault-executor bulkhead',
  CONNECTION_DOCS: 'PII encrypted before storage + full audit trail',
  DRONE_VIDEOS: 'Resumable chunks, constant memory for 1 GB+',
}

export function PoliciesTab({ overview, onChanged }: { overview?: Overview; onChanged: () => void }) {
  const policies = usePoll<Policy[]>('/api/v1/policies', 5000)
  const history = usePoll<Record<string, unknown>[]>('/api/v1/policies/history?limit=15', 10000)
  const analytics = usePoll<{ recommendations: Recommendation[] }>('/api/v1/analytics/summary', 30000)
  const recs = new Map((analytics.data?.recommendations ?? []).map((r) => [r.category, r]))

  const ordered = CATEGORIES.map((c) => policies.data?.find((p) => p.category === c)).filter(Boolean) as Policy[]

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center gap-3">
        <h1 className="text-base font-semibold">Live routing policies</h1>
        <span className="text-xs text-ink-3">Stored in PostgreSQL, applied by every API replica within ~2 s. No code change, no restart.</span>
        <span className="ml-auto flex gap-1.5">
          {(overview?.storages ?? []).map((s) => <HealthPill key={s.storage} status={s.status} label={s.storage} />)}
        </span>
      </div>
      {policies.error && <ErrorNote>{policies.error}</ErrorNote>}
      <div className="grid gap-4 lg:grid-cols-2">
        {ordered.map((p) => (
          <PolicyCard key={`${p.category}-${p.version}`} policy={p} rec={recs.get(p.category)}
                      onSaved={() => { policies.refresh(); history.refresh(); onChanged() }} />
        ))}
      </div>
      <Card title="Change history" subtitle="Every change is versioned and written to the audit log" pad={false}>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[640px]">
            <thead><tr><Th>When</Th><Th>Category</Th><Th>Change</Th><Th>By</Th></tr></thead>
            <tbody>
              {(history.data ?? []).map((h) => {
                const oldP = safeParse(h.old_policy as string)
                const newP = safeParse(h.new_policy as string)
                return (
                  <tr key={String(h.id)}>
                    <Td><span className="num text-ink-2">{dateTime(h.changed_at as string)}</span></Td>
                    <Td><CategoryTag category={h.category as Category} /></Td>
                    <Td><span className="font-mono text-[11px] text-ink-2">{describe(oldP)} → <span className="text-ink">{describe(newP)}</span></span></Td>
                    <Td>{String(h.changed_by)}</Td>
                  </tr>
                )
              })}
              {history.data && history.data.length === 0 && <tr><Td className="text-ink-3">No changes yet — policies are as seeded from config/routing-policies.yml.</Td></tr>}
            </tbody>
          </table>
        </div>
      </Card>
    </div>
  )
}

function safeParse(s?: string): Record<string, unknown> | null {
  try {
    return s ? JSON.parse(s) : null
  } catch {
    return null
  }
}

function describe(p: Record<string, unknown> | null) {
  if (!p) return '—'
  return `${p.primaryStorage}→${p.fallbackStorage} enc=${p.encryptionRequired ? 'on' : 'off'} retries=${p.maxRetries}`
}

function PolicyCard({ policy, rec, onSaved }: { policy: Policy; rec?: Recommendation; onSaved: () => void }) {
  const [primary, setPrimary] = useState<Storage>(policy.primaryStorage)
  const [fallback, setFallback] = useState<Storage>(policy.fallbackStorage)
  const [enc, setEnc] = useState(policy.encryptionRequired)
  const [retries, setRetries] = useState(policy.maxRetries)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [saved, setSaved] = useState(false)

  useEffect(() => {
    if (fallback === primary) setFallback(STORAGES.find((s) => s !== primary) ?? 'DB')
  }, [primary, fallback])

  const dirty = primary !== policy.primaryStorage || fallback !== policy.fallbackStorage || enc !== policy.encryptionRequired || retries !== policy.maxRetries
  const pii = policy.category === 'CONNECTION_DOCS'

  const save = async (override?: Partial<{ primaryStorage: Storage; fallbackStorage: Storage }>) => {
    setBusy(true)
    setError(null)
    try {
      await api(`/api/v1/policies/${policy.category}`, {
        method: 'PUT',
        json: { primaryStorage: override?.primaryStorage ?? primary, fallbackStorage: override?.fallbackStorage ?? fallback, encryptionRequired: enc, maxRetries: retries },
      })
      setSaved(true)
      setTimeout(() => setSaved(false), 2500)
      onSaved()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card
      title={<span className="flex items-center gap-2"><CategoryTag category={policy.category} /><span className="text-ink-3">v{policy.version}</span></span>}
      subtitle={GUARANTEE[policy.category]}
      actions={saved ? <Badge tone="good" icon="check">applied live</Badge> : null}
    >
      <div className="space-y-4">
        <Field label="Primary storage">
          <Segmented<Storage> value={primary} onChange={setPrimary}
                              options={STORAGES.map((s) => ({ value: s, label: s }))} />
        </Field>
        <div className="grid grid-cols-2 gap-3">
          <Field label="Fallback (automatic failover)">
            <select className={inputClass} value={fallback} onChange={(e) => setFallback(e.target.value as Storage)}>
              {STORAGES.filter((s) => s !== primary).map((s) => <option key={s} value={s}>{s}</option>)}
            </select>
          </Field>
          <Field label="Retries before failover">
            <input type="number" min={0} max={5} className={inputClass} value={retries}
                   onChange={(e) => setRetries(Math.max(0, Math.min(5, Number(e.target.value) || 0)))} />
          </Field>
        </div>
        <Toggle checked={enc} onChange={setEnc} disabled={pii}
                title={pii ? 'Personal data: encryption is mandatory and cannot be disabled' : undefined}
                label={<span className="inline-flex items-center gap-1"><Icon name="lock" size={12} /> AES-256-GCM encryption before storage{pii && <span className="text-ink-3"> (mandatory for PII)</span>}</span>} />
        {rec?.recommended && (
          <div className="flex flex-wrap items-center gap-2 rounded-md border border-line bg-page px-3 py-2 text-[11px] text-ink-2">
            <Icon name="activity" size={13} className="text-accent" />
            Analytics recommends <strong className="text-ink">{rec.recommended}</strong>
            {rec.suggestedFallback && <> with fallback <strong className="text-ink">{rec.suggestedFallback}</strong></>}
            <Badge>{rec.confidence} confidence</Badge>
            {rec.recommended !== policy.primaryStorage && (
              <Button className="ml-auto h-6 px-2" onClick={() => {
                setPrimary(rec.recommended!)
                if (rec.suggestedFallback) setFallback(rec.suggestedFallback)
                void save({ primaryStorage: rec.recommended, fallbackStorage: rec.suggestedFallback ?? (STORAGES.find((s) => s !== rec.recommended) as Storage) })
              }}>Apply</Button>
            )}
          </div>
        )}
        <ErrorNote>{error}</ErrorNote>
        <div className="flex items-center justify-between gap-2">
          <span className="text-[11px] text-ink-3">Updated {ago(policy.updatedAt)} by {policy.updatedBy}</span>
          <span className="flex gap-2">
            {dirty && <Button variant="ghost" onClick={() => { setPrimary(policy.primaryStorage); setFallback(policy.fallbackStorage); setEnc(policy.encryptionRequired); setRetries(policy.maxRetries) }}>Reset</Button>}
            <Button variant="primary" icon="check" disabled={!dirty} busy={busy} onClick={() => save()}>Apply policy</Button>
          </span>
        </div>
        <p className="text-[11px] text-ink-3">{CATEGORY_LABEL[policy.category]}: new files go to {primary}; if it fails {retries + 1}× or its circuit is open, they go to {fallback}. Existing files stay where they are (location recorded per file).</p>
      </div>
    </Card>
  )
}
