import { useEffect, useRef, useState } from 'react'
import { api, canManageAlerts, currentRole, currentUser, errorMessage, getToken, isField, setToken, type AppRole } from './api'
import { useAlertStream, usePoll } from './hooks'
import type { Alert, MyTask, Overview } from './types'
import { REGIONS } from './types'
import { Avatar, Badge, Button, ErrorNote, Field, Modal, cx, inputClass } from './components/ui'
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
type NavGroup = 'work' | 'dispatch' | 'system'

const ALL_TABS: { id: TabId; label: string; hint: string; icon: IconName; group: NavGroup; roles: AppRole[] }[] = [
  { id: 'files', label: 'Files & Upload', hint: 'Send and find files', icon: 'file', group: 'work', roles: ['FIELD', 'DISPATCH', 'ADMIN'] },
  { id: 'tasks', label: 'My Tasks', hint: 'Jobs assigned to you', icon: 'clipboard', group: 'work', roles: ['FIELD', 'DISPATCH', 'ADMIN'] },
  { id: 'alerts', label: 'Incidents', hint: 'Alerts and dispatch tickets', icon: 'alert', group: 'dispatch', roles: ['DISPATCH', 'ADMIN'] },
  { id: 'intelligence', label: 'Grid insights', hint: 'How the grid and the system behave', icon: 'map', group: 'dispatch', roles: ['DISPATCH', 'ADMIN'] },
  { id: 'observability', label: 'Observability', hint: 'Live system health', icon: 'activity', group: 'system', roles: ['ADMIN'] },
  { id: 'policies', label: 'Policies', hint: 'Where each kind of file is stored', icon: 'route', group: 'system', roles: ['ADMIN'] },
  { id: 'chaos', label: 'Demo Tools', hint: 'Simulators and failure tests', icon: 'zap', group: 'system', roles: ['ADMIN'] },
  { id: 'users', label: 'Users & Roles', hint: 'Who can do what', icon: 'lock', group: 'system', roles: ['ADMIN'] },
]

const GROUP_LABEL: Record<NavGroup, string> = { work: 'Work', dispatch: 'Dispatch', system: 'System' }
const ROLE_LABEL: Record<AppRole, string> = { FIELD: 'Field crew', DISPATCH: 'Dispatcher', ADMIN: 'Administrator' }

/** Filter visible tabs by role (FIELD, DISPATCH, ADMIN). The API enforces permissions too. */
function visibleTabs() {
  const role = currentRole()
  return ALL_TABS.filter((t) => t.roles.includes(role)).map((t) => {
    if (t.id === 'files' && role === 'FIELD') return { ...t, label: 'Send a file', hint: 'Upload a video or a fault record' }
    if (t.id === 'files' && role === 'DISPATCH') return { ...t, label: 'Files', hint: 'Find, check and download files' }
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
  const [username, setUsername] = useState('')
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
    <main className="grid min-h-full lg:grid-cols-[1.1fr_1fr]">
      <section className="relative hidden overflow-hidden border-r border-white/[0.06] lg:flex lg:flex-col lg:justify-between lg:p-14">
        <GridArt />
        <img src="/ppc_logo.png" alt="PPC" className="relative h-11 w-auto self-start object-contain" />
        <div className="relative max-w-md">
          <h1 className="text-4xl font-semibold leading-[1.15] tracking-tight text-ink">Every file from the field,<br /><span className="text-accent-strong">safe and accounted for.</span></h1>
          <p className="mt-5 text-base leading-relaxed text-ink-2">Meter readings, fault records, customer documents and drone videos arrive in one place, are checked, and reach the right people.</p>
        </div>
        <p className="relative text-xs text-ink-3">Rețele Electrice România · FileGrid</p>
      </section>
      <section className="flex items-center justify-center px-6 py-12">
        <form onSubmit={submit} className="fg-rise w-full max-w-sm space-y-6">
          <img src="/ppc_logo.png" alt="PPC" className="h-9 w-auto object-contain lg:hidden" />
          <div>
            <h2 className="text-2xl font-semibold tracking-tight">Welcome back</h2>
            <p className="mt-1.5 text-sm text-ink-3">Sign in to continue.</p>
          </div>
          <div className="space-y-4">
            <Field label="Username">
              <input className={cx(inputClass, 'h-12 text-base')} value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" autoCapitalize="none" autoFocus placeholder="Your username" />
            </Field>
            <Field label="Password">
              <input className={cx(inputClass, 'h-12 text-base')} type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" placeholder="Your password" />
            </Field>
          </div>
          <ErrorNote>{error}</ErrorNote>
          <Button type="submit" variant="primary" size="lg" busy={busy} className="w-full">Sign in</Button>
          <p className="text-xs leading-relaxed text-ink-3">Forgot your password? Ask your administrator to reset it.</p>
        </form>
      </section>
    </main>
  )
}

/** Quiet decoration for the login screen: a faint power-grid of nodes and lines. */
function GridArt() {
  const nodes: [number, number][] = [[12, 18], [34, 10], [58, 22], [82, 12], [22, 46], [48, 42], [70, 50], [90, 38], [14, 76], [40, 70], [64, 82], [86, 72]]
  const links: [number, number][] = [[0, 1], [1, 2], [2, 3], [0, 4], [1, 5], [2, 5], [3, 7], [4, 5], [5, 6], [6, 7], [4, 8], [5, 9], [6, 10], [7, 11], [8, 9], [9, 10], [10, 11]]
  return (
    <svg className="absolute inset-0 h-full w-full opacity-60" viewBox="0 0 100 100" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      {links.map(([a, b], i) => (
        <line key={i} x1={nodes[a][0]} y1={nodes[a][1]} x2={nodes[b][0]} y2={nodes[b][1]} stroke="rgba(79,211,230,0.16)" strokeWidth="0.18" />
      ))}
      {nodes.map(([x, y], i) => (
        <g key={i}>
          <circle cx={x} cy={y} r="2.6" fill="rgba(34,184,207,0.07)" />
          <circle cx={x} cy={y} r="0.7" fill="rgba(79,211,230,0.7)" />
        </g>
      ))}
    </svg>
  )
}

function NavItem({ t, active, badge, onClick }: { t: { id: TabId; label: string; icon: IconName }; active: boolean; badge?: { n: number; tone: 'accent' | 'crit' }; onClick: () => void }) {
  return (
    <button type="button" onClick={onClick} aria-current={active ? 'page' : undefined}
            className={cx('group relative flex w-full items-center gap-3 rounded-xl px-3.5 py-3 text-left text-[15px] transition-colors md:py-2.5 md:text-sm',
              active ? 'bg-white/[0.08] font-medium text-ink' : 'text-ink-3 hover:bg-white/[0.04] hover:text-ink')}>
      {active && <span className="absolute left-0 top-1/2 h-5 w-[3px] -translate-y-1/2 rounded-r-full bg-accent" />}
      <Icon name={t.icon} size={18} className={active ? 'text-accent-strong' : ''} />
      <span className="flex-1">{t.label}</span>
      {badge && badge.n > 0 && (
        <span className={cx('rounded-full px-2 py-0.5 text-[11px] font-semibold', badge.tone === 'crit' ? 'bg-crit/20 text-[#ff8f8f]' : 'bg-accent/20 text-accent-strong')}>{badge.n}</span>
      )}
    </button>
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
    window.scrollTo({ top: 0 })
  }

  const ov = overview.data
  const activeAlertCount = ov?.activeAlerts.length ?? 0
  const tabs = visibleTabs()
  const groups = (['work', 'dispatch', 'system'] as NavGroup[]).filter((g) => tabs.some((t) => t.group === g))
  const badgeFor = (t: TabId) =>
    t === 'tasks' ? { n: openTasks, tone: 'accent' as const } : t === 'alerts' ? { n: activeAlertCount, tone: 'crit' as const } : undefined
  const user = currentUser()

  const nav = (
    <nav id="main-nav" aria-label="Sections" className="space-y-6">
      {groups.map((g) => (
        <div key={g} className="space-y-1">
          {groups.length > 1 && <div className="px-3.5 pb-1 text-[11px] font-medium uppercase tracking-[0.14em] text-ink-3/80">{GROUP_LABEL[g]}</div>}
          {tabs.filter((t) => t.group === g).map((t) => (
            <NavItem key={t.id} t={t} active={tab === t.id} badge={badgeFor(t.id)} onClick={() => go(t.id)} />
          ))}
        </div>
      ))}
    </nav>
  )

  return (
    <div className="min-h-full md:pl-64">
      {/* Desktop sidebar */}
      <aside className="fixed inset-y-0 left-0 z-30 hidden w-64 flex-col border-r border-white/[0.06] bg-side/85 px-4 py-6 backdrop-blur-xl md:flex">
        <div className="flex items-center gap-3 px-2 pb-8">
          <img src="/ppc_logo.png" alt="PPC" className="h-8 w-auto object-contain" />
          <div className="border-l border-white/10 pl-3 leading-tight">
            <div className="text-[15px] font-semibold">FileGrid</div>
            <div className="text-[11px] text-ink-3">Rețele Electrice</div>
          </div>
        </div>
        <div className="min-h-0 flex-1 overflow-y-auto">{nav}</div>
        <div className="mt-4 space-y-3 border-t border-white/[0.06] pt-4">
          {ov && !isField() && <div className="px-2 font-mono text-[11px] text-ink-3" title="API replica that served the last poll — changes when scaled out">served by {ov.servedBy}</div>}
          <button type="button" onClick={() => setConfirmOut(true)} title="Sign out"
                  className="flex w-full items-center gap-3 rounded-xl px-2 py-2 text-left transition-colors hover:bg-white/[0.05]">
            <Avatar name={user} size={34} />
            <span className="min-w-0 flex-1 leading-tight">
              <span className="block truncate text-sm font-medium">{user}</span>
              <span className="block text-xs text-ink-3">{ROLE_LABEL[role]}</span>
            </span>
            <Icon name="logout" size={16} className="text-ink-3" />
          </button>
        </div>
      </aside>

      {/* Mobile top bar */}
      <header className="sticky top-0 z-40 border-b border-white/[0.06] bg-page/85 backdrop-blur-xl md:hidden">
        <div className="flex items-center gap-3 px-4 py-3">
          <img src="/ppc_logo.png" alt="PPC" className="h-7 w-auto object-contain" />
          <span className="text-[15px] font-semibold">FileGrid</span>
          <div className="ml-auto flex items-center gap-2.5">
            {overview.error && <Badge tone="crit" icon="wifiOff">Offline</Badge>}
            <button type="button" onClick={() => setConfirmOut(true)} title="Sign out" aria-label={`Signed in as ${user} (${ROLE_LABEL[role]}). Sign out`}
                    className="flex items-center gap-2 rounded-full bg-white/[0.06] py-1 pl-1 pr-3">
              <Avatar name={user} size={28} />
              <span className="max-w-[6.5rem] truncate text-xs font-medium">{user}</span>
            </button>
            <button type="button" onClick={() => setMenuOpen((o) => !o)} aria-label={menuOpen ? 'Close menu' : 'Open menu'} aria-expanded={menuOpen} aria-controls="mobile-nav"
                    className="inline-flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-white/[0.08] text-ink">
              <Icon name={menuOpen ? 'x' : 'menu'} size={20} />
            </button>
          </div>
        </div>
        {menuOpen && (
          <div id="mobile-nav" className="fg-rise max-h-[calc(100vh-4.5rem)] overflow-y-auto border-t border-white/[0.06] px-3 pb-4 pt-3">{nav}</div>
        )}
      </header>

      {/* Desktop status strip */}
      <div className="sticky top-0 z-20 hidden items-center justify-end gap-3 px-10 pt-5 md:flex">
        {overview.error && <Badge tone="crit" icon="wifiOff">API unreachable</Badge>}
        {canAlert && <Button variant="primary" icon="alert" onClick={() => setAlertModal(true)}>Trigger Alert</Button>}
      </div>

      {canAlert && (
        <Button variant="primary" icon="alert" onClick={() => setAlertModal(true)} aria-label="Trigger Alert"
                className="fixed bottom-5 right-5 z-40 h-14! w-14! rounded-full! shadow-xl md:hidden" style={{ right: 'max(1.25rem, env(safe-area-inset-right))', bottom: 'max(1.25rem, env(safe-area-inset-bottom))' }} />
      )}

      <Modal open={confirmOut} onClose={() => setConfirmOut(false)} title="Sign out?">
        <div className="space-y-5">
          <p className="text-sm text-ink-2">You are signed in as <strong className="text-ink">{user}</strong> ({ROLE_LABEL[role]}).</p>
          <div className="flex justify-end gap-2">
            <Button size="lg" onClick={() => setConfirmOut(false)}>Stay signed in</Button>
            <Button variant="primary" size="lg" icon="logout" onClick={onLogout}>Sign out</Button>
          </div>
        </div>
      </Modal>

      <TaskToast tasks={mine.data} onOpen={() => go('tasks')} />

      {!isField() && (
        <AlertToast
          alerts={ov?.activeAlerts ?? []}
          actionLabel="Open in Incidents →"
          onOpen={() => go('alerts')}
        />
      )}

      <main key={tab} className="mx-auto max-w-6xl px-5 pb-24 pt-6 md:px-10 md:pb-16 md:pt-4">
        {tab === 'files' && <FilesTab openTasks={openTasks} onOpenTasks={() => go('tasks')} />}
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
