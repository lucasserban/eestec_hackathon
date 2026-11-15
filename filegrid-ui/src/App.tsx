import { useEffect, useRef, useState } from 'react'
import { api, canManageAlerts, currentRole, currentUser, errorMessage, getToken, isField, setToken, type AppRole } from './api'
import { useAlertStream, usePoll } from './hooks'
import type { Alert, MyTask, Overview } from './types'
import { REGIONS } from './types'
import { Badge, Button, ErrorNote, Field, Modal, cx, inputClass } from './components/ui'
import { Icon, type IconName } from './components/icons'
import { ago } from './format'
import { FilesTab } from './tabs/FilesTab'
import { AlertsTab } from './tabs/AlertsTab'
import { MyTasksTab, TaskToast, openTaskCount } from './tabs/MyTasksTab'
import { PoliciesTab } from './tabs/PoliciesTab'
import { ObservabilityTab } from './tabs/ObservabilityTab'
import { IntelligenceTab } from './tabs/IntelligenceTab'
import { ChaosTab } from './tabs/ChaosTab'
import { UsersTab } from './tabs/UsersTab'

type TabId = 'files' | 'tasks' | 'alerts' | 'policies' | 'observability' | 'intelligence' | 'chaos' | 'users'

const ALL_TABS: { id: TabId; label: string; icon: IconName; roles: AppRole[] }[] = [
  { id: 'files', label: 'Files & Upload', icon: 'file', roles: ['FIELD', 'DISPATCH', 'ADMIN'] },
  { id: 'tasks', label: 'My Tasks', icon: 'clipboard', roles: ['FIELD', 'DISPATCH', 'ADMIN'] },
  { id: 'alerts', label: 'Business Alerts', icon: 'alert', roles: ['DISPATCH'] },
  { id: 'observability', label: 'Observability', icon: 'activity', roles: ['ADMIN'] },
  { id: 'intelligence', label: 'Business & Grid', icon: 'map', roles: ['DISPATCH', 'ADMIN'] },
  { id: 'policies', label: 'Policies', icon: 'route', roles: ['ADMIN'] },
  { id: 'chaos', label: 'Demo Tools', icon: 'zap', roles: ['ADMIN'] },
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
          <img src="/ppc_logo.png" alt="PPC" className="h-9 w-auto object-contain" />
          <div className="border-l border-line pl-3">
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
  const [menuOpen, setMenuOpen] = useState(false)
  const [confirmOut, setConfirmOut] = useState(false)
  const overview = usePoll<Overview>('/api/v1/metrics/overview', 3000)
  const mine = usePoll<MyTask[]>('/api/v1/alerts/mine', 4000)
  const [alertsVersion, setAlertsVersion] = useState(0)
  // Server push: refresh everything alert-related the moment an alert/ticket changes.
  useAlertStream(() => {
    overview.refresh()
    mine.refresh()
    setAlertsVersion((v) => v + 1)
  })
  const openTasks = openTaskCount(mine.data)
  const role = currentRole()
  const canAlert = canManageAlerts()

  useEffect(() => {
    const onHash = () => setTab(readHash())
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])

  const go = (t: TabId) => {
    window.location.hash = t
    setTab(t)
    setMenuOpen(false)
  }

  const ov = overview.data
  const activeAlertCount = ov?.activeAlerts.length ?? 0
  const roleTone = role === 'ADMIN' ? 'warn' : role === 'DISPATCH' ? 'accent' : 'good'
  return (
    <div className="min-h-full">
      <header className="sticky top-0 z-40 border-b border-line bg-page/90 backdrop-blur-md">
        <div className="mx-auto flex max-w-6xl items-center gap-x-6 gap-y-2 px-4 py-3 sm:px-8 md:flex-wrap md:px-14 lg:px-20">
          <div className="flex shrink-0 items-center gap-3">
            <img src="/ppc_logo.png" alt="PPC" className="h-8 w-auto object-contain" />
            <div className="border-l border-line pl-3 leading-tight">
              <div className="text-sm font-semibold text-ink">FileGrid</div>
            </div>
          </div>
          <div className="ml-auto flex min-w-0 items-center gap-2 md:gap-3">
            {ov && !isField() && <span className="hidden font-mono text-xs text-ink-3 lg:inline" title="API replica that served the last poll — changes when scaled out">served by {ov.servedBy}</span>}
            {overview.error && (
              <span className="absolute left-4 top-full mt-2 sm:left-8 md:static md:mt-0"><Badge tone="crit" icon="wifiOff">API unreachable</Badge></span>
            )}
            {canAlert && (
              <span className="hidden md:inline-flex">
                <Button variant="primary" icon="alert" onClick={() => setAlertModal(true)}>Trigger Alert</Button>
              </span>
            )}
            <span className="hidden md:inline-flex"><Badge tone={roleTone}>{currentUser()} · {role}</Badge></span>
            <span className="hidden md:inline-flex"><Button variant="ghost" icon="logout" onClick={onLogout}>Sign out</Button></span>
            <button type="button" onClick={() => setConfirmOut(true)} title="Sign out" aria-label={`Signed in as ${currentUser()} (${role}). Sign out`}
                    className="min-w-0 max-w-[11rem] overflow-hidden rounded-md md:hidden">
              <Badge tone={roleTone} icon="logout">{currentUser()} · {role}</Badge>
            </button>
            <button type="button" onClick={() => setMenuOpen((o) => !o)} aria-label={menuOpen ? 'Close menu' : 'Open menu'} aria-expanded={menuOpen} aria-controls="main-nav"
                    className="inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-full border border-edge bg-card-2 text-ink hover:bg-raise md:hidden">
              <Icon name={menuOpen ? 'x' : 'menu'} size={18} />
            </button>
          </div>
        </div>
        <nav id="main-nav" className={cx('mx-auto max-w-6xl flex-col gap-1 px-4 pb-2 sm:px-8 md:flex md:flex-row md:justify-between md:gap-3 md:overflow-x-auto md:px-14 md:pb-0 lg:px-20', menuOpen ? 'flex' : 'hidden')} aria-label="Sections">
          {visibleTabs().map((t) => (
            <button key={t.id} type="button" onClick={() => go(t.id)} aria-current={tab === t.id ? 'page' : undefined}
                    className={cx('inline-flex w-full items-center gap-2 whitespace-nowrap border-b-0 border-l-2 px-3.5 py-3 text-sm font-medium transition-colors md:w-auto md:border-b-2 md:border-l-0',
                      tab === t.id ? 'border-accent text-ink' : 'border-transparent text-ink-3 hover:text-ink')}>
              <Icon name={t.icon} size={16} />
              <span>{t.label}</span>
              {t.id === 'tasks' && openTasks > 0 && (
                <span className="rounded-full bg-accent/25 px-1.5 py-0.5 text-[10px] font-semibold text-accent">{openTasks}</span>
              )}
              {t.id === 'alerts' && activeAlertCount > 0 && (
                <span className="rounded-full bg-crit/20 px-1.5 py-0.5 text-[10px] font-semibold text-[#ff8f8f]">
                  {activeAlertCount}
                </span>
              )}
            </button>
          ))}
        </nav>
      </header>

      <Modal open={confirmOut} onClose={() => setConfirmOut(false)} title="Sign out?">
        <div className="space-y-4">
          <p className="text-sm text-ink-2">You are signed in as {currentUser()} ({role}).</p>
          <div className="flex justify-end gap-2">
            <Button onClick={() => setConfirmOut(false)}>Cancel</Button>
            <Button variant="primary" icon="logout" onClick={onLogout}>Sign out</Button>
          </div>
        </div>
      </Modal>

      {canAlert && (
        <Button variant="primary" icon="alert" onClick={() => setAlertModal(true)} aria-label="Trigger Alert"
                className="fixed bottom-5 right-5 z-40 h-12! w-12! rounded-full! shadow-lg md:hidden" style={{ right: 'max(1.25rem, env(safe-area-inset-right))', bottom: 'max(1.25rem, env(safe-area-inset-bottom))' }} />
      )}

      <TaskToast tasks={mine.data} onOpen={() => go('tasks')} />

      {!isField() && (
        <AlertToast
          alerts={ov?.activeAlerts ?? []}
          actionLabel={role === 'DISPATCH' ? 'Open in Business Alerts →' : 'Open in Observability →'}
          onOpen={() => {
            go(role === 'DISPATCH' ? 'alerts' : 'observability')
          }}
        />
      )}

      <main className="mx-auto max-w-6xl px-4 py-6 sm:px-8 md:px-14 md:py-10 lg:px-20">
        {tab === 'files' && <FilesTab />}
        {tab === 'tasks' && <MyTasksTab tasks={mine.data} onChanged={() => { mine.refresh(); overview.refresh() }} />}
        {tab === 'alerts' && <AlertsTab overview={ov} version={alertsVersion} onChanged={() => { overview.refresh(); mine.refresh() }} />}
        {tab === 'policies' && <PoliciesTab overview={ov} onChanged={overview.refresh} />}
        {tab === 'observability' && <ObservabilityTab overview={ov} />}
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

function AlertToast({ alerts, actionLabel, onOpen }: { alerts: Alert[]; actionLabel: string; onOpen: () => void }) {
  const seenRef = useRef<Set<string>>(new Set())
  const [current, setCurrent] = useState<Alert | null>(null)
  const [visible, setVisible] = useState(false)

  useEffect(() => {
    const open = alerts.filter((a) => !a.acknowledgedAt)
    let newest: Alert | null = null
    for (const a of open) {
      const sig = `${a.id}:${a.occurrences}:${a.lastSeen}`
      if (!seenRef.current.has(sig)) {
        seenRef.current.add(sig)
        if (!newest || a.lastSeen > newest.lastSeen) {
          newest = a
        }
      }
    }
    if (newest) {
      setCurrent(newest)
      requestAnimationFrame(() => {
        requestAnimationFrame(() => setVisible(true))
      })
    }
  }, [alerts])

  useEffect(() => {
    if (!current) return
    const hideTimer = window.setTimeout(() => setVisible(false), 10000)
    const removeTimer = window.setTimeout(() => setCurrent(null), 10350)
    return () => {
      window.clearTimeout(hideTimer)
      window.clearTimeout(removeTimer)
    }
  }, [current])

  if (!current) return null
  const isCrit = current.severity === 'CRITICAL'

  const closeToast = (e: React.MouseEvent) => {
    e.stopPropagation()
    setVisible(false)
    window.setTimeout(() => setCurrent(null), 300)
  }

  return (
    <div
      role="alert"
      onClick={() => {
        setVisible(false)
        window.setTimeout(() => setCurrent(null), 300)
        onOpen()
      }}
      className={cx(
        'fixed top-20 right-5 z-50 w-72 cursor-pointer rounded-xl border p-3 shadow-2xl backdrop-blur-md transition-all duration-300 ease-out hover:scale-[1.01]',
        visible ? 'translate-x-0 opacity-100' : 'translate-x-[120%] opacity-0 pointer-events-none',
        isCrit ? 'border-crit/70 bg-[#261215]/95' : 'border-warn/60 bg-[#241d11]/95'
      )}
    >
      <div className="flex items-center justify-between gap-2">
        <Badge tone={isCrit ? 'crit' : 'warn'} icon={isCrit ? 'shieldAlert' : 'alert'}>
          {current.severity}
        </Badge>
        <div className="flex items-center gap-1.5">
          <span className="text-[10px] text-ink-3">
            {current.occurrences > 1 ? `×${current.occurrences} · ` : ''}{ago(current.lastSeen)}
          </span>
          <button
            type="button"
            aria-label="Close alert notification"
            onClick={closeToast}
            className="flex h-5 w-5 items-center justify-center rounded-md text-ink-3 transition-colors hover:bg-white/10 hover:text-ink"
          >
            <Icon name="x" size={13} />
          </button>
        </div>
      </div>
      <div className="mt-1.5 truncate text-xs font-semibold text-ink">{current.title}</div>
      <p className="mt-0.5 line-clamp-2 text-[11px] text-ink-2">{current.message}</p>
      <div className="mt-1.5 flex items-center justify-between text-[10px] font-medium text-accent">
        <span>{actionLabel}</span>
      </div>
    </div>
  )
}
