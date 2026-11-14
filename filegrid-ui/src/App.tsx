import { useEffect, useState } from 'react'
import { api, canViewObservability, currentRole, currentUser, errorMessage, getToken, isField, setToken, type AppRole } from './api'
import { usePoll } from './hooks'
import type { Alert, Overview } from './types'
import { REGIONS } from './types'
import { Badge, Button, ErrorNote, Field, HealthPill, Modal, cx, inputClass } from './components/ui'
import { Icon, type IconName } from './components/icons'
import { ago } from './format'
import { FilesTab } from './tabs/FilesTab'
import { PoliciesTab } from './tabs/PoliciesTab'
import { ObservabilityTab } from './tabs/ObservabilityTab'
import { IntelligenceTab } from './tabs/IntelligenceTab'
import { ChaosTab } from './tabs/ChaosTab'
import { UsersTab } from './tabs/UsersTab'

type TabId = 'files' | 'policies' | 'observability' | 'intelligence' | 'chaos' | 'users'

const ALL_TABS: { id: TabId; label: string; icon: IconName; roles: AppRole[] }[] = [
  { id: 'files', label: 'Files & Upload', icon: 'file', roles: ['FIELD', 'DISPATCH', 'ADMIN'] },
  { id: 'observability', label: 'Observability', icon: 'activity', roles: ['DISPATCH', 'ADMIN'] },
  { id: 'intelligence', label: 'Business & Grid', icon: 'map', roles: ['DISPATCH', 'ADMIN'] },
  { id: 'policies', label: 'Policies', icon: 'route', roles: ['ADMIN'] },
  { id: 'chaos', label: 'Demo & Chaos', icon: 'zap', roles: ['ADMIN'] },
  { id: 'users', label: 'Users & Roles', icon: 'lock', roles: ['ADMIN'] },
]

/** Filter visible tabs by role (FIELD, DISPATCH, ADMIN). The API enforces permissions too. */
function visibleTabs() {
  const role = currentRole()
  return ALL_TABS.filter((t) => t.roles.includes(role)).map((t) => {
    if (t.id === 'files' && role === 'FIELD') return { ...t, label: 'Field Upload (Mobile)' }
    if (t.id === 'files' && role === 'DISPATCH') return { ...t, label: 'Stored Files & Dispatch' }
    return t
  })
}

function readHash(): TabId {
  const h = window.location.hash.replace('#', '') as TabId
  return visibleTabs().some((t) => t.id === h) ? h : 'files'
}

export default function App() {
  const [authed, setAuthed] = useState(Boolean(getToken()))
  useEffect(() => {
    const onLogout = () => setAuthed(false)
    window.addEventListener('filegrid:logout', onLogout)
    return () => window.removeEventListener('filegrid:logout', onLogout)
  }, [])
  if (!authed) return <Login onLogin={() => setAuthed(true)} />
  return <Shell onLogout={() => { setToken(null); setAuthed(false) }} />
}

function Login({ onLogin }: { onLogin: () => void }) {
  const [username, setUsername] = useState('admin')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const r = await api<{ token: string }>('/api/v1/auth/login', { json: { username, password } })
      setToken(r.token)
      onLogin()
    } catch (err) {
      setError(errorMessage(err))
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="flex min-h-full items-center justify-center px-4 py-10">
      <form onSubmit={submit} className="w-full max-w-sm space-y-4 rounded-xl border border-line bg-card p-6">
        <div className="flex items-center gap-3">
          <span className="flex h-10 w-10 items-center justify-center rounded-lg bg-accent/15 text-accent"><Icon name="bolt" size={22} /></span>
          <div>
            <h1 className="text-base font-semibold">FileGrid PPC</h1>
            <p className="text-xs text-ink-3">Rețele Electrice România · secure file routing</p>
          </div>
        </div>
        <label className="block space-y-1">
          <span className="text-[11px] uppercase tracking-wide text-ink-3">Username</span>
          <input className={inputClass} value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" />
        </label>
        <label className="block space-y-1">
          <span className="text-[11px] uppercase tracking-wide text-ink-3">Password</span>
          <input className={inputClass} type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" autoFocus />
        </label>
        <ErrorNote>{error}</ErrorNote>
        <Button type="submit" variant="primary" busy={busy} className="w-full">Sign in</Button>
        <p className="text-[11px] leading-relaxed text-ink-3">Credentials are generated into <code className="font-mono">.env</code> by <code className="font-mono">./start.sh</code> and printed at the end of startup.</p>
      </form>
    </main>
  )
}

function Shell({ onLogout }: { onLogout: () => void }) {
  const [tab, setTab] = useState<TabId>(readHash)
  const [alertModal, setAlertModal] = useState(false)
  const overview = usePoll<Overview>('/api/v1/metrics/overview', 3000)
  const role = currentRole()
  const canAlert = canViewObservability()

  useEffect(() => {
    const onHash = () => setTab(readHash())
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])

  const go = (t: TabId) => {
    window.location.hash = t
    setTab(t)
  }

  const ov = overview.data
  const roleTone = role === 'ADMIN' ? 'warn' : role === 'DISPATCH' ? 'accent' : 'good'
  return (
    <div className="min-h-full">
      <header className="sticky top-0 z-40 border-b border-line bg-page/95 backdrop-blur">
        <div className="mx-auto flex max-w-[1500px] flex-wrap items-center gap-x-6 gap-y-2 px-4 py-2.5">
          <div className="flex items-center gap-2.5">
            <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-accent/15 text-accent"><Icon name="bolt" size={18} /></span>
            <div className="leading-tight">
              <div className="text-sm font-semibold">FileGrid PPC</div>
              <div className="text-[11px] text-ink-3">Muntenia · Banat · Dobrogea</div>
            </div>
          </div>
          {!isField() && (
            <div className="flex flex-wrap items-center gap-1.5">
              {(ov?.storages ?? []).map((s) => (
                <span key={s.storage} title={s.detail}>
                  <HealthPill status={s.status} label={s.storage} />
                </span>
              ))}
              {ov && (
                <Badge tone={ov.simulation.meterMode === 'STORM' || ov.simulation.faultMode === 'STORM' ? 'warn' : 'neutral'} icon="activity"
                       title="Current load regime (simulator)">
                  meters {ov.simulation.meterMode} · faults {ov.simulation.faultMode}
                </Badge>
              )}
            </div>
          )}
          <div className="ml-auto flex items-center gap-2.5">
            {ov && !isField() && <span className="hidden font-mono text-[11px] text-ink-3 lg:inline" title="API replica that served the last poll — changes when scaled out">served by {ov.servedBy}</span>}
            {overview.error && <Badge tone="crit" icon="wifiOff">API unreachable</Badge>}
            {canAlert && (
              <Button variant="primary" icon="alert" className="h-7 px-2.5 text-xs" onClick={() => setAlertModal(true)}>
                Trigger Alert
              </Button>
            )}
            <Badge tone={roleTone}>{currentUser()} · {role}</Badge>
            <Button variant="ghost" icon="logout" onClick={onLogout}>Sign out</Button>
          </div>
        </div>
        <nav className="mx-auto flex max-w-[1500px] gap-1 overflow-x-auto px-3" aria-label="Sections">
          {visibleTabs().map((t) => (
            <button key={t.id} type="button" onClick={() => go(t.id)} aria-current={tab === t.id ? 'page' : undefined}
                    className={cx('inline-flex items-center gap-1.5 whitespace-nowrap border-b-2 px-3 py-2 text-xs transition-colors',
                      tab === t.id ? 'border-accent text-ink' : 'border-transparent text-ink-3 hover:text-ink')}>
              <Icon name={t.icon} size={14} /> {t.label}
            </button>
          ))}
        </nav>
      </header>

      {!isField() && <AlertBanner alerts={ov?.activeAlerts ?? []} canManage={canAlert} onOpen={() => go('observability')} onChanged={overview.refresh} />}

      <main className="mx-auto max-w-[1500px] px-4 py-5">
        {tab === 'files' && <FilesTab />}
        {tab === 'policies' && <PoliciesTab overview={ov} onChanged={overview.refresh} />}
        {tab === 'observability' && <ObservabilityTab overview={ov} onAlertTriggered={overview.refresh} />}
        {tab === 'intelligence' && <IntelligenceTab />}
        {tab === 'chaos' && <ChaosTab overview={ov} onChanged={overview.refresh} />}
        {tab === 'users' && <UsersTab />}
      </main>

      <ManualAlertModal open={alertModal} onClose={() => setAlertModal(false)} onCreated={overview.refresh} />
    </div>
  )
}

export function ManualAlertModal({ open, onClose, onCreated }: { open: boolean; onClose: () => void; onCreated: () => void }) {
  const [title, setTitle] = useState('')
  const [message, setMessage] = useState('')
  const [severity, setSeverity] = useState<'WARNING' | 'CRITICAL' | 'INFO'>('WARNING')
  const [region, setRegion] = useState<string>('Dobrogea')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const applyPreset = (t: string, m: string, sev: 'WARNING' | 'CRITICAL' | 'INFO', reg: string) => {
    setTitle(t)
    setMessage(m)
    setSeverity(sev)
    setRegion(reg)
  }

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await api('/api/v1/alerts', { json: { title, message, severity, region } })
      setTitle('')
      setMessage('')
      onCreated()
      onClose()
    } catch (err) {
      setError(errorMessage(err))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Modal open={open} onClose={onClose} title="Trigger Manual Dispatch Alert">
      <form onSubmit={submit} className="space-y-3">
        <div className="space-y-1.5">
          <span className="text-[11px] uppercase tracking-wide text-ink-3">Quick dispatch presets</span>
          <div className="flex flex-wrap gap-1.5">
            <Button className="h-7 text-xs" onClick={() => applyPreset('Avarie LEA 110kV — Echipă în teren', 'Declanșare protecție de distanță în stația ST-DOB-042. Echipa de intervenție și drona au fost trimise pentru inspecție.', 'CRITICAL', 'Dobrogea')}>
              🚨 Avarie LEA 110kV (Dobrogea)
            </Button>
            <Button className="h-7 text-xs" onClick={() => applyPreset('Cod Portocaliu Furtună — Risc Vânt', 'Rafale peste 80 km/h prognozate. Monitorizare sporită pe înregistrările de defect și liniile aeriene.', 'WARNING', 'Dobrogea')}>
              ⛈️ Alertă Furtună
            </Button>
            <Button className="h-7 text-xs" onClick={() => applyPreset('Suprasarcină Trafo MT/JT', 'Vârf de sarcină raportat de contoarele inteligente în Muntenia. Verificați telemetria.', 'WARNING', 'Muntenia')}>
              ⚡ Suprasarcină Trafo (Muntenia)
            </Button>
          </div>
        </div>
        <div className="grid grid-cols-2 gap-3">
          <Field label="Severity">
            <select className={inputClass} value={severity} onChange={(e) => setSeverity(e.target.value as 'WARNING' | 'CRITICAL' | 'INFO')}>
              <option value="CRITICAL">CRITICAL</option>
              <option value="WARNING">WARNING</option>
              <option value="INFO">INFO</option>
            </select>
          </Field>
          <Field label="Region">
            <select className={inputClass} value={region} onChange={(e) => setRegion(e.target.value)}>
              <option value="">All regions</option>
              {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
            </select>
          </Field>
        </div>
        <Field label="Alert Title">
          <input className={inputClass} placeholder="e.g. Linie 110kV indisponibilă ST-DOB-042" value={title} onChange={(e) => setTitle(e.target.value)} required />
        </Field>
        <Field label="Dispatch Message / Instructions">
          <textarea className={cx(inputClass, 'min-h-[80px] py-2')} placeholder="Detalii pentru dispecerat și echipele din teren…" value={message} onChange={(e) => setMessage(e.target.value)} required />
        </Field>
        <ErrorNote>{error}</ErrorNote>
        <div className="flex justify-end gap-2 pt-1">
          <Button variant="ghost" onClick={onClose}>Cancel</Button>
          <Button type="submit" variant="primary" icon="alert" busy={busy} disabled={!title.trim() || !message.trim()}>
            Broadcast Alert
          </Button>
        </div>
      </form>
    </Modal>
  )
}

function AlertBanner({ alerts, canManage, onOpen, onChanged }: { alerts: Alert[]; canManage: boolean; onOpen: () => void; onChanged: () => void }) {
  const open = alerts.filter((a) => !a.acknowledgedAt)
  if (open.length === 0) return null
  const critical = open.filter((a) => a.severity === 'CRITICAL').length
  return (
    <div className={cx('border-b', critical > 0 ? 'border-crit/50 bg-crit/10' : 'border-warn/40 bg-warn/8')} role="alert">
      <div className="mx-auto flex max-w-[1500px] flex-col gap-1.5 px-4 py-2">
        {open.slice(0, 3).map((a) => (
          <div key={a.id} className="flex flex-wrap items-center gap-2 text-xs">
            <Badge tone={a.severity === 'CRITICAL' ? 'crit' : a.severity === 'WARNING' ? 'warn' : 'neutral'} icon={a.severity === 'CRITICAL' ? 'shieldAlert' : 'alert'}>
              {a.severity}
            </Badge>
            <span className="font-medium text-ink">{a.title}</span>
            <span className="min-w-0 flex-1 truncate text-ink-2" title={a.message}>{a.message}</span>
            <span className="text-[11px] text-ink-3">{a.occurrences > 1 ? `×${a.occurrences} · ` : ''}{ago(a.lastSeen)}</span>
            {canManage && <Button variant="ghost" className="h-6 px-2" onClick={async () => { await api(`/api/v1/alerts/${a.id}/ack`, { method: 'POST' }); onChanged() }}>Acknowledge</Button>}
          </div>
        ))}
        {canManage && open.length > 3 && (
          <button type="button" className="self-start text-[11px] text-ink-2 underline" onClick={onOpen}>+{open.length - 3} more active alerts</button>
        )}
      </div>
    </div>
  )
}
