import { useEffect, useState } from 'react'
import { api, currentUser, errorMessage, getToken, isAdmin, setToken } from './api'
import { usePoll } from './hooks'
import type { Alert, Overview } from './types'
import { Badge, Button, ErrorNote, HealthPill, cx, inputClass } from './components/ui'
import { Icon, type IconName } from './components/icons'
import { ago } from './format'
import { FilesTab } from './tabs/FilesTab'
import { PoliciesTab } from './tabs/PoliciesTab'
import { ObservabilityTab } from './tabs/ObservabilityTab'
import { IntelligenceTab } from './tabs/IntelligenceTab'
import { ChaosTab } from './tabs/ChaosTab'
import { UsersTab } from './tabs/UsersTab'

type TabId = 'files' | 'policies' | 'observability' | 'intelligence' | 'chaos' | 'users'

const ALL_TABS: { id: TabId; label: string; icon: IconName; adminOnly?: boolean }[] = [
  { id: 'files', label: 'Files & Upload', icon: 'file' },
  { id: 'policies', label: 'Policies', icon: 'route', adminOnly: true },
  { id: 'observability', label: 'Observability', icon: 'activity', adminOnly: true },
  { id: 'intelligence', label: 'Business & Grid', icon: 'map', adminOnly: true },
  { id: 'chaos', label: 'Demo & Chaos', icon: 'zap', adminOnly: true },
  { id: 'users', label: 'Users', icon: 'lock', adminOnly: true },
]

/** Regular users only see the Files tab; admins see everything. The API enforces this too. */
function visibleTabs() {
  const admin = isAdmin()
  return ALL_TABS.filter((t) => admin || !t.adminOnly)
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
  const overview = usePoll<Overview>('/api/v1/metrics/overview', 3000)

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
          <div className="ml-auto flex items-center gap-3">
            {ov && <span className="hidden font-mono text-[11px] text-ink-3 sm:inline" title="API replica that served the last poll — changes when scaled out">served by {ov.servedBy}</span>}
            {overview.error && <Badge tone="crit" icon="wifiOff">API unreachable</Badge>}
            <span className="hidden text-[11px] text-ink-3 sm:inline">{currentUser()} · {isAdmin() ? 'ADMIN' : 'USER'}</span>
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

      <AlertBanner alerts={ov?.activeAlerts ?? []} canManage={isAdmin()} onOpen={() => go('observability')} onChanged={overview.refresh} />

      <main className="mx-auto max-w-[1500px] px-4 py-5">
        {tab === 'files' && <FilesTab />}
        {tab === 'policies' && <PoliciesTab overview={ov} onChanged={overview.refresh} />}
        {tab === 'observability' && <ObservabilityTab overview={ov} />}
        {tab === 'intelligence' && <IntelligenceTab />}
        {tab === 'chaos' && <ChaosTab overview={ov} onChanged={overview.refresh} />}
        {tab === 'users' && <UsersTab />}
      </main>
    </div>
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
