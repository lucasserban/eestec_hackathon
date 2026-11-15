import { useEffect, useMemo, useState } from 'react'
import { api, errorMessage } from '../api'
import { ManualAlertModal } from '../App'
import { usePoll } from '../hooks'
import type { Alert, AlertTicket, AssigneeGroup, AssigneeUser, AssigneesResponse, Overview } from '../types'
import { REGIONS } from '../types'
import { ago, dateTime, num } from '../format'
import { Avatar, Badge, Button, Drawer, Empty, ErrorNote, Field, KV, Modal, PageHeader, Segmented, Stat, cx, inputClass } from '../components/ui'
import { Icon } from '../components/icons'

type ViewFilter = 'active' | 'assigned' | 'resolved' | 'all'
type SeverityFilter = 'ALL' | 'CRITICAL' | 'WARNING' | 'INFO'
type Priority = 'P1' | 'P2' | 'P3' | 'P4'

const FALLBACK_GROUPS: AssigneeGroup[] = [
  { id: 'grp-dobrogea-field', name: 'Echipa Intervenție Dobrogea', role: 'FIELD', region: 'Dobrogea', description: 'High/Medium voltage intervention crew & substation technicians (Constanța / Tulcea)', membersCount: 6 },
  { id: 'grp-muntenia-field', name: 'Echipa Intervenție Muntenia', role: 'FIELD', region: 'Muntenia', description: 'Urban & feeder intervention squad (București / Ilfov / Giurgiu)', membersCount: 8 },
  { id: 'grp-banat-field', name: 'Echipa Intervenție Banat', role: 'FIELD', region: 'Banat', description: 'Regional line & transformer maintenance crew (Timiș / Arad / Caraș-Severin)', membersCount: 5 },
  { id: 'grp-uav-drone', name: 'Echipa Inspecție Dronă UAV', role: 'FIELD', region: 'All', description: 'Thermal & HD corridor inspection unit for 110kV overhead lines (LEA)', membersCount: 4 },
  { id: 'grp-pram-relays', name: 'Brigada PRAM & Protecții Reluare', role: 'FIELD', region: 'All', description: 'Protection relay engineers, COMTRADE fault analysis & distance protection', membersCount: 4 },
  { id: 'grp-smart-meter', name: 'Brigada Contorizare & Antifraudă', role: 'FIELD', region: 'All', description: 'Smart meter seal audit, EN 50160 voltage verification & concentrator comms', membersCount: 5 },
  { id: 'grp-dispatch-shift', name: 'Tura Dispecerat Central', role: 'DISPATCH', region: 'All', description: 'Central grid dispatch operators & SCADA switching coordinators', membersCount: 3 },
  { id: 'grp-platform-admin', name: 'Echipa Platformă & Stocare IT', role: 'ADMIN', region: 'All', description: 'Storage backends (S3/FTP/DB), bulkhead isolation & ingestion pipeline on-call', membersCount: 3 },
]

const FALLBACK_USERS: AssigneeUser[] = [
  { username: 'teren_dobrogea_1', role: 'FIELD', region: 'Dobrogea', specialty: 'LEA 110kV & Substation Crew Lead' },
  { username: 'teren_dobrogea_2', role: 'FIELD', region: 'Dobrogea', specialty: 'PRAM & Fault Record Technician' },
  { username: 'teren_muntenia_1', role: 'FIELD', region: 'Muntenia', specialty: 'MT/JT Transformer & Feeder Specialist' },
  { username: 'teren_muntenia_2', role: 'FIELD', region: 'Muntenia', specialty: 'Smart Metering & Tamper Inspector' },
  { username: 'teren_banat_1', role: 'FIELD', region: 'Banat', specialty: 'Regional Field Intervention Engineer' },
  { username: 'operator_drona_uav', role: 'FIELD', region: 'Dobrogea', specialty: 'UAV Thermal & Line Inspection Pilot' },
  { username: 'inginer_pram', role: 'FIELD', region: 'Muntenia', specialty: 'Relay Protection & COMTRADE Analyst' },
  { username: 'dispecer_sef', role: 'DISPATCH', region: 'All', specialty: 'Shift Supervisor · SCADA & Switching' },
]

const ASSESSMENT_CATEGORIES = [
  'EN 50160 Voltage Deviation (Substation / Feeder Tap)',
  'Phase Overcurrent / Transformer Overload (> 40 A)',
  'Smart Meter Tampering / Possible Fraud Inspection',
  'Unusual Consumption Spike (μ + 3σ Load Event)',
  'Regional Telemetry Drop / Data Concentrator Outage',
  'Cascading High/Critical Line Faults (Severe Weather)',
  'High Fault Record Ingest Latency (SLO Breach)',
  'Meter Ingest Errors / Duplicate Retry Storm',
  'Storage Backend Failover / Infrastructure Degradation',
  'Manual Dispatch Operational Intervention',
]

const ACTION_DIRECTIVES = [
  'Field Crew On-Site Substation & Feeder Inspection',
  'Launch Drone (UAV) Thermal & Visual Line Inspection',
  'Request COMTRADE Fault Record Upload & Relay Analysis',
  'Smart Meter Physical Seal & Wiring Audit',
  'Remote SCADA Breaker Switching & Tap Rebalancing',
  'Inspect Regional Data Concentrator & Field Comms',
  'Escalate to Platform / Storage Engineering On-Call',
]

const CHECKLIST_ITEMS = [
  'Telemetry & 24h regional baseline metrics verified',
  'Affected meters, feeders or substation assets identified',
  'Assigned user(s) / intervention group(s) briefed on scope',
  'Safety & SCADA switching clearance recorded in dispatch log',
]

const INTERNAL_DETAIL_KEYS = new Set([
  'ticket',
  'assignedUsers',
  'assignedGroups',
  'priority',
  'resolutionNotes',
])

function extractRegion(a: Alert): string | undefined {
  const fromDetails = a.details?.region
  if (typeof fromDetails === 'string' && fromDetails.trim()) return fromDetails.trim()
  for (const r of REGIONS) {
    if (a.title.includes(r) || a.message.includes(r)) return r
  }
  return undefined
}

function extractTicket(a: Alert): AlertTicket | undefined {
  const raw = a.details?.ticket
  if (raw && typeof raw === 'object') {
    const t = raw as Partial<AlertTicket>
    return {
      status: a.resolvedAt ? 'RESOLVED' : (t.status ?? 'IN_PROGRESS'),
      priority: (t.priority as Priority) ?? (a.severity === 'CRITICAL' ? 'P1' : a.severity === 'WARNING' ? 'P2' : 'P3'),
      assignedUsers: Array.isArray(t.assignedUsers) ? t.assignedUsers.map(String) : [],
      assignedGroups: Array.isArray(t.assignedGroups) ? t.assignedGroups.map(String) : [],
      assessmentCategory: t.assessmentCategory ?? 'General Dispatch Assessment',
      actionRequired: t.actionRequired ?? 'Field / Dispatch Verification',
      sla: t.sla ?? '2h',
      notes: t.notes ?? '',
      checklist: Array.isArray(t.checklist) ? t.checklist.map(String) : [],
      assessedBy: t.assessedBy ?? a.acknowledgedBy ?? 'dispatch',
      assessedAt: t.assessedAt ?? a.acknowledgedAt ?? a.lastSeen,
      resolvedBy: t.resolvedBy ?? (a.resolvedAt ? a.acknowledgedBy : undefined),
      resolvedAt: t.resolvedAt ?? a.resolvedAt,
      acceptedBy: t.acceptedBy && typeof t.acceptedBy === 'object' ? t.acceptedBy : undefined,
    }
  }
  return undefined
}

function defaultCategoryForRule(rule: string): string {
  if (rule === 'GRID_VOLTAGE') return ASSESSMENT_CATEGORIES[0]
  if (rule === 'GRID_OVERCURRENT') return ASSESSMENT_CATEGORIES[1]
  if (rule === 'GRID_TAMPER') return ASSESSMENT_CATEGORIES[2]
  if (rule === 'GRID_CONSUMPTION_SPIKE') return ASSESSMENT_CATEGORIES[3]
  if (rule === 'GRID_READINGS_LOW' || rule === 'GRID_READINGS_HIGH') return ASSESSMENT_CATEGORIES[4]
  if (rule === 'GRID_FAULT_CLUSTER') return ASSESSMENT_CATEGORIES[5]
  if (rule === 'FAULT_LATENCY') return ASSESSMENT_CATEGORIES[6]
  if (rule === 'METER_ERRORS' || rule === 'METER_DUPLICATES' || rule === 'METER_INGEST_STOPPED') return ASSESSMENT_CATEGORIES[7]
  if (rule === 'FAILOVER' || rule === 'STORAGE_DOWN') return ASSESSMENT_CATEGORIES[8]
  return ASSESSMENT_CATEGORIES[9]
}

function defaultActionForRule(rule: string): string {
  if (rule === 'GRID_TAMPER') return ACTION_DIRECTIVES[3]
  if (rule === 'GRID_FAULT_CLUSTER') return ACTION_DIRECTIVES[1]
  if (rule === 'FAULT_LATENCY') return ACTION_DIRECTIVES[2]
  if (rule === 'GRID_READINGS_LOW') return ACTION_DIRECTIVES[5]
  if (rule === 'GRID_OVERCURRENT') return ACTION_DIRECTIVES[4]
  if (rule === 'METER_ERRORS' || rule === 'STORAGE_DOWN' || rule === 'FAILOVER') return ACTION_DIRECTIVES[6]
  return ACTION_DIRECTIVES[0]
}

/** Plain-language names for the technical alert rules. */
const RULE_LABEL: Record<string, string> = {
  GRID_VOLTAGE: 'Voltage out of range',
  GRID_OVERCURRENT: 'Overcurrent',
  GRID_TAMPER: 'Possible meter tampering',
  GRID_CONSUMPTION_SPIKE: 'Unusual consumption',
  GRID_READINGS_LOW: 'Fewer readings than usual',
  GRID_READINGS_HIGH: 'More readings than usual',
  GRID_FAULT_CLUSTER: 'Cluster of faults',
  FAULT_LATENCY: 'Fault records are slow',
  METER_ERRORS: 'Meter data errors',
  METER_DUPLICATES: 'Duplicate meter data',
  METER_INGEST_STOPPED: 'Meter data stopped',
  STORAGE_DOWN: 'Storage unavailable',
  FAILOVER: 'Using backup storage',
  MANUAL_DISPATCH: 'Raised by dispatch',
}
const ruleLabel = (rule: string) => RULE_LABEL[rule] ?? rule.replace(/_/g, ' ').toLowerCase().replace(/^\w/, (c) => c.toUpperCase())
const severityWord = (s: Alert['severity']) => (s === 'CRITICAL' ? 'Critical' : s === 'WARNING' ? 'Warning' : 'Info')
const priorityTone = (p?: Priority) => (p === 'P1' ? 'crit' : p === 'P2' ? 'warn' : p === 'P3' ? 'accent' : 'neutral')

type IncidentState = { label: string; tone: 'good' | 'crit' | 'warn' | 'accent'; icon: 'checkCircle' | 'alert' | 'clock' | 'users' }
function incidentState(a: Alert): IncidentState {
  const t = extractTicket(a)
  const assigned = Boolean(t && (t.assignedUsers.length > 0 || t.assignedGroups.length > 0))
  if (a.resolvedAt) return { label: 'Solved', tone: 'good', icon: 'checkCircle' }
  if (assigned) return { label: 'Being handled', tone: 'accent', icon: 'users' }
  if (a.acknowledgedAt) return { label: 'Seen, not assigned', tone: 'warn', icon: 'clock' }
  return { label: 'Needs attention', tone: 'crit', icon: 'alert' }
}

const RAIL: Record<string, string> = { CRITICAL: 'bg-crit', WARNING: 'bg-warn', INFO: 'bg-accent' }

export function AlertsTab({ overview, version = 0, onChanged }: { overview?: Overview; version?: number; onChanged?: () => void }) {
  const [view, setView] = useState<ViewFilter>('active')
  const [severityFilter, setSeverityFilter] = useState<SeverityFilter>('ALL')
  const [regionFilter, setRegionFilter] = useState<string>('ALL')
  const [assigneeFilter, setAssigneeFilter] = useState<string>('ALL')
  const [search, setSearch] = useState('')
  const [manualOpen, setManualOpen] = useState(false)
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [modalTarget, setModalTarget] = useState<{ alert: Alert; defaultResolve: boolean } | null>(null)

  // Always fetch up to 200 alerts (active + resolved) so we can filter and show stats accurately
  const alertsPoll = usePoll<Alert[]>('/api/v1/alerts?active=false&limit=200', 4000)
  // Server push (SSE) bumps `version` → refetch immediately, no manual refresh needed.
  useEffect(() => {
    if (version > 0) alertsPoll.refresh()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [version])
  const assigneesPoll = usePoll<AssigneesResponse>('/api/v1/alerts/assignees', 15000)

  const allAlerts = alertsPoll.data ?? overview?.activeAlerts ?? []
  const users = assigneesPoll.data?.users?.length ? assigneesPoll.data.users : FALLBACK_USERS
  const groups = assigneesPoll.data?.groups?.length ? assigneesPoll.data.groups : FALLBACK_GROUPS

  const refreshAll = () => {
    alertsPoll.refresh()
    onChanged?.()
  }

  const stats = useMemo(() => {
    const active = allAlerts.filter((a) => !a.resolvedAt)
    const critical = active.filter((a) => a.severity === 'CRITICAL')
    const assignedActive = active.filter((a) => {
      const t = extractTicket(a)
      return t && (t.assignedUsers.length > 0 || t.assignedGroups.length > 0)
    })
    const unassignedActive = active.length - assignedActive.length
    const resolved = allAlerts.filter((a) => Boolean(a.resolvedAt))
    return {
      activeCount: active.length,
      unassignedCount: unassignedActive,
      assignedCount: assignedActive.length,
      criticalCount: critical.length,
      resolvedCount: resolved.length,
    }
  }, [allAlerts])

  // Compute workload per group and user across all alerts
  const workload = useMemo(() => {
    const groupCounts: Record<string, { active: number; resolved: number }> = {}
    const userCounts: Record<string, { active: number; resolved: number }> = {}
    for (const a of allAlerts) {
      const t = extractTicket(a)
      if (!t) continue
      const isResolved = Boolean(a.resolvedAt)
      for (const g of t.assignedGroups) {
        groupCounts[g] ??= { active: 0, resolved: 0 }
        if (isResolved) groupCounts[g].resolved += 1
        else groupCounts[g].active += 1
      }
      for (const u of t.assignedUsers) {
        userCounts[u] ??= { active: 0, resolved: 0 }
        if (isResolved) userCounts[u].resolved += 1
        else userCounts[u].active += 1
      }
    }
    return { groupCounts, userCounts }
  }, [allAlerts])

  const filtered = useMemo(() => {
    return allAlerts.filter((a) => {
      const t = extractTicket(a)
      const hasAssignees = Boolean(t && (t.assignedUsers.length > 0 || t.assignedGroups.length > 0))
      if (view === 'active' && a.resolvedAt) return false
      if (view === 'assigned' && (a.resolvedAt || !hasAssignees)) return false
      if (view === 'resolved' && !a.resolvedAt) return false

      if (severityFilter !== 'ALL' && a.severity !== severityFilter) return false

      const reg = extractRegion(a)
      if (regionFilter !== 'ALL') {
        if (regionFilter === 'PLATFORM' && reg) return false
        if (regionFilter !== 'PLATFORM' && reg !== regionFilter) return false
      }

      if (assigneeFilter !== 'ALL') {
        if (!t) return false
        if (!t.assignedGroups.includes(assigneeFilter) && !t.assignedUsers.includes(assigneeFilter)) return false
      }

      if (search.trim()) {
        const q = search.trim().toLowerCase()
        const hay = [
          `#tkt-${a.id}`,
          String(a.id),
          a.title,
          a.message,
          a.rule,
          ruleLabel(a.rule),
          reg ?? '',
          ...(t?.assignedUsers ?? []),
          ...(t?.assignedGroups ?? []),
          t?.assessmentCategory ?? '',
          t?.notes ?? '',
        ]
          .join(' ')
          .toLowerCase()
        if (!hay.includes(q)) return false
      }
      return true
    })
  }, [allAlerts, view, severityFilter, regionFilter, assigneeFilter, search])

  const selected = selectedId == null ? null : allAlerts.find((a) => a.id === selectedId) ?? null

  const ack = async (a: Alert) => {
    await api(`/api/v1/alerts/${a.id}/ack`, { method: 'POST' })
    refreshAll()
  }

  return (
    <div className="space-y-9">
      <PageHeader
        title="Incidents"
        subtitle="Things that need attention. Open one, decide who should handle it, and follow it until it is solved."
        actions={
          <>
            <Button variant="ghost" icon="refresh" onClick={refreshAll}>Refresh</Button>
            <Button variant="primary" icon="plus" onClick={() => setManualOpen(true)}>Raise an alert</Button>
          </>
        }
      />

      <ManualAlertModal open={manualOpen} onClose={() => setManualOpen(false)} onCreated={refreshAll} />

      {alertsPoll.error && <ErrorNote>{alertsPoll.error}</ErrorNote>}

      <div className="fg-rise grid grid-cols-2 gap-x-8 gap-y-6 border-y border-white/[0.07] py-7 md:grid-cols-4">
        <Stat label="Need attention" value={num(stats.activeCount)} tone={stats.activeCount > 0 ? 'warn' : 'good'}
              hint={stats.activeCount === 0 ? 'Nothing open' : `${stats.unassignedCount} with nobody assigned`} />
        <Stat label="Critical" value={num(stats.criticalCount)} tone={stats.criticalCount > 0 ? 'crit' : 'good'}
              hint={stats.criticalCount > 0 ? 'Send someone now' : 'No critical incidents'} />
        <Stat label="Being handled" value={num(stats.assignedCount)} tone={stats.assignedCount > 0 ? 'warn' : undefined} hint="A team or person is on it" />
        <Stat label="Solved" value={num(stats.resolvedCount)} tone="good" hint="Assessed and closed" />
      </div>

      <section className="space-y-4">
        <div className="flex flex-wrap items-center gap-3">
          <Segmented<ViewFilter>
            value={view}
            onChange={setView}
            options={[
              { value: 'active', label: `To do (${stats.activeCount})` },
              { value: 'assigned', label: `Being handled (${stats.assignedCount})` },
              { value: 'resolved', label: `Solved (${stats.resolvedCount})` },
              { value: 'all', label: `All (${allAlerts.length})` },
            ]}
          />
          <Segmented<SeverityFilter>
            size="sm"
            value={severityFilter}
            onChange={setSeverityFilter}
            options={[
              { value: 'ALL', label: 'Any severity' },
              { value: 'CRITICAL', label: 'Critical' },
              { value: 'WARNING', label: 'Warning' },
              { value: 'INFO', label: 'Info' },
            ]}
          />
        </div>
        <div className="flex flex-wrap items-center gap-2.5">
          <div className="relative min-w-[14rem] flex-1 sm:max-w-md">
            <Icon name="search" size={16} className="pointer-events-none absolute left-4 top-1/2 -translate-y-1/2 text-ink-3" />
            <input
              className={cx(inputClass, 'rounded-full pl-10')}
              placeholder="Search by title, place, number or person"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          <select className={cx(inputClass, 'w-auto rounded-full px-4')} value={regionFilter} onChange={(e) => setRegionFilter(e.target.value)} aria-label="Filter by region">
            <option value="ALL">Any region</option>
            {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
            <option value="PLATFORM">System-wide</option>
          </select>
          <select className={cx(inputClass, 'w-auto max-w-[16rem] rounded-full px-4')} value={assigneeFilter} onChange={(e) => setAssigneeFilter(e.target.value)} aria-label="Filter by team or person">
            <option value="ALL">Any team or person</option>
            <optgroup label="Teams">{groups.map((g) => <option key={g.id} value={g.name}>{g.name}</option>)}</optgroup>
            <optgroup label="People">{users.map((u) => <option key={u.username} value={u.username}>{u.username}</option>)}</optgroup>
          </select>
        </div>
      </section>

      {filtered.length === 0 ? (
        <Empty icon="checkCircle">
          {view === 'active' ? 'Nothing needs attention right now. Everything the system watches is within its limits.' : 'No incidents match these filters.'}
        </Empty>
      ) : (
        <ul className="-mt-3">
          {filtered.map((a) => <IncidentRow key={a.id} alert={a} onOpen={() => setSelectedId(a.id)} />)}
        </ul>
      )}

      <details className="group text-sm text-ink-3">
        <summary className="cursor-pointer list-none px-1 py-2 hover:text-ink-2">
          <span className="inline-flex items-center gap-2"><Icon name="chevronRight" size={14} className="transition-transform group-open:rotate-90" /> Who is busy right now?</span>
        </summary>
        <div className="space-y-5 pt-3">
          <div>
            <div className="mb-2 text-xs font-medium text-ink-3">Teams</div>
            <div className="flex flex-wrap gap-2">
              {groups.map((g) => {
                const counts = workload.groupCounts[g.name] ?? { active: 0, resolved: 0 }
                const on = assigneeFilter === g.name
                return (
                  <button key={g.id} type="button" title={g.description} onClick={() => setAssigneeFilter(on ? 'ALL' : g.name)}
                          className={cx('inline-flex items-center gap-2 rounded-full px-3.5 py-1.5 text-sm transition-colors',
                            on ? 'bg-accent/20 text-ink ring-1 ring-accent' : counts.active > 0 ? 'bg-warn/12 text-ink' : 'bg-white/[0.05] text-ink-2 hover:text-ink')}>
                    <Icon name="users" size={14} />
                    {g.name}
                    {counts.active > 0 && <span className="rounded-full bg-warn/25 px-1.5 text-[11px] font-semibold text-warn">{counts.active}</span>}
                  </button>
                )
              })}
            </div>
          </div>
          <div>
            <div className="mb-2 text-xs font-medium text-ink-3">People</div>
            <div className="flex flex-wrap gap-2">
              {users.map((u) => {
                const counts = workload.userCounts[u.username] ?? { active: 0, resolved: 0 }
                const on = assigneeFilter === u.username
                return (
                  <button key={u.username} type="button" title={`${u.specialty} (${u.role} · ${u.region})`} onClick={() => setAssigneeFilter(on ? 'ALL' : u.username)}
                          className={cx('inline-flex items-center gap-2 rounded-full py-1 pl-1 pr-3.5 text-sm transition-colors',
                            on ? 'bg-accent/20 text-ink ring-1 ring-accent' : counts.active > 0 ? 'bg-warn/12 text-ink' : 'bg-white/[0.05] text-ink-2 hover:text-ink')}>
                    <Avatar name={u.username} size={24} />
                    {u.username}
                    {counts.active > 0 && <span className="rounded-full bg-warn/25 px-1.5 text-[11px] font-semibold text-warn">{counts.active}</span>}
                  </button>
                )
              })}
            </div>
          </div>
        </div>
      </details>

      <Drawer
        open={selected !== null}
        onClose={() => setSelectedId(null)}
        title={selected?.title ?? ''}
        subtitle={selected ? `#TKT-${String(selected.id).padStart(4, '0')} · ${ruleLabel(selected.rule)}` : undefined}
        width="max-w-2xl"
      >
        {selected && (
          <IncidentDetail
            alert={selected}
            onAck={() => ack(selected)}
            onOpenModal={(defaultResolve) => {
              setModalTarget({ alert: selected, defaultResolve })
              setSelectedId(null)
            }}
            onSelectAssignee={(name) => {
              setAssigneeFilter((cur) => (cur === name ? 'ALL' : name))
              setSelectedId(null)
            }}
          />
        )}
      </Drawer>

      {modalTarget && (
        <ResolveTicketModal
          alert={modalTarget.alert}
          defaultResolve={modalTarget.defaultResolve}
          users={users}
          groups={groups}
          onClose={() => setModalTarget(null)}
          onSaved={() => {
            setModalTarget(null)
            refreshAll()
          }}
        />
      )}
    </div>
  )
}

/** One incident in the list: a coloured rail for severity, then what happened, where, and who has it. */
function IncidentRow({ alert: a, onOpen }: { alert: Alert; onOpen: () => void }) {
  const ticket = extractTicket(a)
  const region = extractRegion(a)
  const st = incidentState(a)
  const people = [...(ticket?.assignedGroups ?? []), ...(ticket?.assignedUsers ?? [])]
  return (
    <li>
      <button type="button" onClick={onOpen}
              className="group relative flex w-full items-center gap-4 border-b border-white/[0.06] py-5 pl-5 pr-2 text-left transition-colors hover:bg-white/[0.03]">
        <span className={cx('absolute bottom-4 left-0 top-4 w-1 rounded-full', a.resolvedAt ? 'bg-good/60' : RAIL[a.severity])} />
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
            <h3 className="min-w-0 truncate text-base font-medium">{a.title}</h3>
            {a.occurrences > 1 && <span className="num text-xs text-ink-3">happened {a.occurrences} times</span>}
          </div>
          <div className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-ink-3">
            <span>{ruleLabel(a.rule)}</span>
            {region && <span className="inline-flex items-center gap-1"><Icon name="map" size={13} /> {region}</span>}
            <span title={dateTime(a.firstSeen)}>{ago(a.lastSeen)}</span>
          </div>
        </div>
        <div className="hidden items-center gap-4 md:flex">
          {ticket?.priority && !a.resolvedAt && <Badge tone={priorityTone(ticket.priority)}>{ticket.priority}</Badge>}
          {people.length > 0 && (
            <span className="flex -space-x-2">
              {people.slice(0, 3).map((p) => <span key={p} className="rounded-full ring-2 ring-page"><Avatar name={p} size={28} /></span>)}
              {people.length > 3 && <span className="flex h-7 w-7 items-center justify-center rounded-full bg-white/10 text-[11px] ring-2 ring-page">+{people.length - 3}</span>}
            </span>
          )}
        </div>
        <Badge tone={st.tone} icon={st.icon}>{st.label}</Badge>
        <Icon name="chevronRight" size={18} className="text-ink-3 transition-transform group-hover:translate-x-0.5" />
      </button>
    </li>
  )
}

/** The full story of one incident, with the three things a dispatcher can do about it. */
function IncidentDetail({
  alert: a,
  onAck,
  onOpenModal,
  onSelectAssignee,
}: {
  alert: Alert
  onAck: () => Promise<void>
  onOpenModal: (defaultResolve: boolean) => void
  onSelectAssignee: (name: string) => void
}) {
  const [ackBusy, setAckBusy] = useState(false)
  const ticket = extractTicket(a)
  const region = extractRegion(a)
  const isResolved = Boolean(a.resolvedAt)
  const isAssigned = Boolean(ticket && (ticket.assignedUsers.length > 0 || ticket.assignedGroups.length > 0))
  const st = incidentState(a)
  const telemetryEntries = Object.entries(a.details ?? {}).filter(([k, v]) => !INTERNAL_DETAIL_KEYS.has(k) && v !== null && v !== undefined)

  return (
    <div className="space-y-8">
      <div className="flex flex-wrap items-center gap-2">
        <Badge tone={st.tone} icon={st.icon}>{st.label}</Badge>
        <Badge tone={a.severity === 'CRITICAL' ? 'crit' : a.severity === 'WARNING' ? 'warn' : 'accent'}>{severityWord(a.severity)}</Badge>
        {ticket?.priority && <Badge tone={priorityTone(ticket.priority)}>Priority {ticket.priority}</Badge>}
        {region && <Badge tone="neutral" icon="map">{region}</Badge>}
        {a.occurrences > 1 && <Badge tone="neutral">happened {a.occurrences} times</Badge>}
      </div>

      <p className="text-base leading-relaxed text-ink-2">{a.message}</p>

      {telemetryEntries.length > 0 && (
        <section>
          <h3 className="mb-3 text-sm font-semibold text-ink">What the system saw</h3>
          <KV rows={telemetryEntries.map(([k, v]) => [k.replace(/([A-Z]|\d+)/g, ' $1').replace(/_/g, ' ').toLowerCase().replace(/^\w/, (c) => c.toUpperCase()), typeof v === 'object' ? JSON.stringify(v) : String(v)])} />
        </section>
      )}

      {ticket && (
        <section className="space-y-4 rounded-2xl bg-white/[0.04] p-5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="flex items-center gap-2 text-sm font-semibold"><Icon name="clipboard" size={16} className="text-accent-strong" /> The plan</h3>
            <span className="text-xs text-ink-3">set by {ticket.assessedBy} · {ago(ticket.assessedAt)}</span>
          </div>
          {(ticket.assignedGroups.length > 0 || ticket.assignedUsers.length > 0) && (
            <div>
              <div className="mb-2 text-xs text-ink-3">Who is on it <span className="text-ink-3/70">(tap to see only their incidents)</span></div>
              <div className="flex flex-wrap gap-2">
                {ticket.assignedGroups.map((g) => (
                  <button key={g} type="button" onClick={() => onSelectAssignee(g)} className="inline-flex items-center gap-2 rounded-full bg-accent/15 px-3 py-1.5 text-sm text-accent-strong hover:bg-accent/25">
                    <Icon name="users" size={14} /> {g}
                  </button>
                ))}
                {ticket.assignedUsers.map((u) => (
                  <button key={u} type="button" onClick={() => onSelectAssignee(u)} className="inline-flex items-center gap-2 rounded-full bg-white/[0.07] py-1 pl-1 pr-3 text-sm hover:bg-white/[0.12]">
                    <Avatar name={u} size={24} /> {u}
                  </button>
                ))}
              </div>
            </div>
          )}
          {ticket.acceptedBy && Object.keys(ticket.acceptedBy).length > 0 && (
            <div className="flex flex-wrap items-center gap-2 text-sm">
              <span className="text-ink-3">Accepted by</span>
              {Object.entries(ticket.acceptedBy).map(([u, at]) => <Badge key={u} tone="good" icon="checkCircle">{u} · {ago(at)}</Badge>)}
            </div>
          )}
          <KV rows={[
            ['What to do', ticket.actionRequired],
            ['Why', ticket.assessmentCategory],
            ['Deadline', ticket.sla],
          ]} />
          {ticket.notes && <p className="rounded-xl bg-black/20 p-3.5 text-sm leading-relaxed text-ink-2"><span className="font-semibold text-ink">Notes: </span>{ticket.notes}</p>}
          {ticket.checklist.length > 0 && (
            <ul className="space-y-1.5 text-sm text-ink-2">
              {ticket.checklist.map((item) => <li key={item} className="flex items-start gap-2"><Icon name="check" size={15} className="mt-0.5 shrink-0 text-[#6fe0a3]" />{item}</li>)}
            </ul>
          )}
          {ticket.resolvedBy && <p className="text-sm text-[#6fe0a3]">Solved by {ticket.resolvedBy}{a.resolvedAt ? ` · ${dateTime(a.resolvedAt)}` : ''}</p>}
        </section>
      )}

      <p className="text-xs text-ink-3">
        First seen {dateTime(a.firstSeen)}
        {a.acknowledgedBy ? ` · seen by ${a.acknowledgedBy}${a.acknowledgedAt ? ` ${ago(a.acknowledgedAt)}` : ''}` : ''}
      </p>

      <div className="sticky bottom-0 -mx-6 -mb-5 flex flex-wrap items-center gap-2.5 border-t border-white/[0.07] bg-[#0c1015]/95 px-6 py-4 backdrop-blur">
        {!isResolved ? (
          <>
            <Button variant="primary" size="lg" icon="users" className="flex-1" onClick={() => onOpenModal(false)}>
              {isAssigned ? 'Change the team' : 'Assign someone'}
            </Button>
            <Button size="lg" icon="checkCircle" className="flex-1" onClick={() => onOpenModal(true)}>Mark as solved</Button>
            {!a.acknowledgedAt && (
              <Button variant="ghost" size="lg" busy={ackBusy} onClick={async () => { setAckBusy(true); try { await onAck() } finally { setAckBusy(false) } }}>
                I have seen it
              </Button>
            )}
          </>
        ) : (
          <Button size="lg" icon="clipboard" className="w-full" onClick={() => onOpenModal(true)}>Edit the plan</Button>
        )}
      </div>
    </div>
  )
}

function ResolveTicketModal({
  alert: a,
  defaultResolve,
  users,
  groups,
  onClose,
  onSaved,
}: {
  alert: Alert
  defaultResolve: boolean
  users: AssigneeUser[]
  groups: AssigneeGroup[]
  onClose: () => void
  onSaved: () => void
}) {
  const existing = extractTicket(a)
  const region = extractRegion(a)

  const [resolveNow, setResolveNow] = useState<boolean>(defaultResolve)
  const [priority, setPriority] = useState<Priority>(
    existing?.priority ?? (a.severity === 'CRITICAL' ? 'P1' : a.severity === 'WARNING' ? 'P2' : 'P3')
  )
  const [assessmentCategory, setAssessmentCategory] = useState<string>(
    existing?.assessmentCategory ?? defaultCategoryForRule(a.rule)
  )
  const [actionRequired, setActionRequired] = useState<string>(
    existing?.actionRequired ?? defaultActionForRule(a.rule)
  )
  const [sla, setSla] = useState<string>(
    existing?.sla ?? (a.severity === 'CRITICAL' ? '30m' : a.severity === 'WARNING' ? '2h' : '8h')
  )
  const [selectedGroups, setSelectedGroups] = useState<string[]>(existing?.assignedGroups ?? [])
  const [selectedUsers, setSelectedUsers] = useState<string[]>(existing?.assignedUsers ?? [])
  const [customUser, setCustomUser] = useState('')
  const [userRoleFilter, setUserRoleFilter] = useState<'ALL' | 'FIELD' | 'DISPATCH' | 'ADMIN'>('ALL')
  const [notes, setNotes] = useState<string>(existing?.notes ?? '')
  const [checklist, setChecklist] = useState<string[]>(
    existing?.checklist?.length ? existing.checklist : [CHECKLIST_ITEMS[0], CHECKLIST_ITEMS[1]]
  )
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  // Auto-recommend initial group/user if none selected yet
  useEffect(() => {
    if (selectedGroups.length > 0 || selectedUsers.length > 0) return
    const rec = computeRecommendedAssignees(a, region, groups, users)
    setSelectedGroups(rec.groups)
    setSelectedUsers(rec.users)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [a.id])

  const toggleGroup = (name: string) => {
    setSelectedGroups((prev) => (prev.includes(name) ? prev.filter((x) => x !== name) : [...prev, name]))
  }

  const toggleUser = (username: string) => {
    setSelectedUsers((prev) => (prev.includes(username) ? prev.filter((x) => x !== username) : [...prev, username]))
  }

  const addCustomUser = () => {
    const clean = customUser.trim()
    if (!clean) return
    if (!selectedUsers.includes(clean)) {
      setSelectedUsers((prev) => [...prev, clean])
    }
    setCustomUser('')
  }

  const toggleChecklist = (item: string) => {
    setChecklist((prev) => (prev.includes(item) ? prev.filter((x) => x !== item) : [...prev, item]))
  }

  const applyRecommendation = () => {
    const rec = computeRecommendedAssignees(a, region, groups, users)
    setSelectedGroups(rec.groups)
    setSelectedUsers(rec.users)
  }

  const filteredUsers = users.filter((u) => userRoleFilter === 'ALL' || u.role === userRoleFilter)
  const totalAssignees = selectedGroups.length + selectedUsers.length

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (totalAssignees === 0) {
      setError('Please assign the task to at least one user or group of users before submitting.')
      return
    }
    setBusy(true)
    setError(null)
    try {
      const payload = {
        assignedUsers: selectedUsers,
        assignedGroups: selectedGroups,
        priority,
        assessmentCategory,
        actionRequired,
        sla,
        notes: notes.trim() || `Assessed as ${assessmentCategory}. Task assigned to ${[...selectedGroups, ...selectedUsers].join(', ')}.`,
        checklist,
        resolve: resolveNow,
      }
      const endpoint = resolveNow ? `/api/v1/alerts/${a.id}/resolve` : `/api/v1/alerts/${a.id}/assign`
      await api(endpoint, { method: 'POST', json: payload })
      onSaved()
    } catch (err) {
      setError(errorMessage(err))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Modal
      open={true}
      onClose={onClose}
      wide
      title={`#TKT-${String(a.id).padStart(4, '0')} — who handles this?`}
    >
      <form onSubmit={submit} className="space-y-5">
        {/* Alert Banner */}
        <div className="rounded-lg border border-line bg-card-2 p-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone={a.severity === 'CRITICAL' ? 'crit' : a.severity === 'WARNING' ? 'warn' : 'accent'}>
              {a.severity}
            </Badge>
            {region && <Badge tone="neutral" icon="map">{region}</Badge>}
            <span className="font-mono text-xs text-ink-3">{a.rule}</span>
            <span className="ml-auto text-xs font-semibold text-ink">{a.title}</span>
          </div>
          <p className="mt-1.5 text-xs text-ink-2">{a.message}</p>
        </div>

        {/* Mode Selector: Resolve vs Keep In Progress */}
        <div className="grid gap-3 sm:grid-cols-2">
          <button
            type="button"
            onClick={() => setResolveNow(true)}
            className={cx(
              'flex flex-col gap-1 rounded-xl border-2 p-3 text-left transition-all',
              resolveNow
                ? 'border-accent bg-accent/12 text-ink'
                : 'border-line bg-page text-ink-2 hover:border-edge'
            )}
          >
            <div className="flex items-center gap-2 text-xs font-semibold">
              <Icon name="checkCircle" size={16} className={resolveNow ? 'text-accent' : 'text-ink-3'} />
              <span>Assign the team and mark it solved</span>
            </div>
            <p className="text-[11px] text-ink-3">
              Pick who goes, add a note, and close the incident.
            </p>
          </button>

          <button
            type="button"
            onClick={() => setResolveNow(false)}
            className={cx(
              'flex flex-col gap-1 rounded-xl border-2 p-3 text-left transition-all',
              !resolveNow
                ? 'border-accent bg-accent/12 text-ink'
                : 'border-line bg-page text-ink-2 hover:border-edge'
            )}
          >
            <div className="flex items-center gap-2 text-xs font-semibold">
              <Icon name="users" size={16} className={!resolveNow ? 'text-accent' : 'text-ink-3'} />
              <span>Assign the team and keep it open</span>
            </div>
            <p className="text-[11px] text-ink-3">
              Pick who goes. The incident stays open until you solve it.
            </p>
          </button>
        </div>

        {/* Step 1: Task Assessment & Priority */}
        <details className="group rounded-xl bg-white/[0.03] p-4"><summary className="cursor-pointer list-none text-sm text-ink-2"><span className="inline-flex items-center gap-2"><Icon name="chevronRight" size={14} className="transition-transform group-open:rotate-90" /> Urgency and deadline <span className="text-ink-3">(already filled in: {priority}, {sla})</span></span></summary><div className="mt-4"><div className="space-y-3 rounded-xl border border-line bg-card-2/50 p-3.5">
          <div className="text-xs font-semibold text-ink">1. Incident Assessment & SLA Priority</div>
          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <Field label="Ticket Priority">
              <select className={inputClass} value={priority} onChange={(e) => setPriority(e.target.value as Priority)}>
                <option value="P1">P1 — Immediate (&lt; 30m)</option>
                <option value="P2">P2 — Urgent (&lt; 2h)</option>
                <option value="P3">P3 — Standard (&lt; 8h)</option>
                <option value="P4">P4 — Routine (&lt; 24h)</option>
              </select>
            </Field>
            <Field label="Target SLA">
              <select className={inputClass} value={sla} onChange={(e) => setSla(e.target.value)}>
                <option value="30m">30 minutes</option>
                <option value="1h">1 hour</option>
                <option value="2h">2 hours</option>
                <option value="4h">4 hours</option>
                <option value="8h">8 hours</option>
                <option value="24h">24 hours</option>
              </select>
            </Field>
            <Field label="Root Cause / Assessment Category">
              <select className={inputClass} value={assessmentCategory} onChange={(e) => setAssessmentCategory(e.target.value)}>
                {ASSESSMENT_CATEGORIES.map((c) => (
                  <option key={c} value={c}>{c}</option>
                ))}
              </select>
            </Field>
            <Field label="Required Action Directive">
              <select className={inputClass} value={actionRequired} onChange={(e) => setActionRequired(e.target.value)}>
                {ACTION_DIRECTIVES.map((d) => (
                  <option key={d} value={d}>{d}</option>
                ))}
              </select>
            </Field>
          </div>
        </div>

        </div></details>

        {/* Step 2: Assign to User Group(s) and/or Individual User(s) */}
        <div className="space-y-3.5 rounded-xl border border-line bg-card-2/50 p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <div className="text-xs font-semibold text-ink">
                1. Who should handle it?
              </div>
              <p className="text-[11px] text-ink-3">
                Choose one or more teams or people. Not sure? Use the suggestion.
              </p>
            </div>
            <Button variant="secondary" icon="zap" className="h-7 px-2.5 text-xs" onClick={applyRecommendation}>
              Suggest a team
            </Button>
          </div>

          {/* Active Selection Chips */}
          <div className="flex flex-wrap items-center gap-1.5 rounded-lg border border-line bg-page px-3 py-2 text-xs">
            <span className="font-medium text-ink-3">Assigned ({totalAssignees}):</span>
            {selectedGroups.map((g) => (
              <Badge key={g} tone="accent" icon="users">
                {g}
                <button type="button" onClick={() => toggleGroup(g)} className="ml-1 hover:text-ink" aria-label={`Remove ${g}`}>
                  ×
                </button>
              </Badge>
            ))}
            {selectedUsers.map((u) => (
              <Badge key={u} tone="good" icon="user">
                {u}
                <button type="button" onClick={() => toggleUser(u)} className="ml-1 hover:text-ink" aria-label={`Remove ${u}`}>
                  ×
                </button>
              </Badge>
            ))}
            {totalAssignees === 0 && (
              <span className="text-warn">None selected — pick at least one group or user below</span>
            )}
          </div>

          {/* User Groups Grid */}
          <div className="space-y-1.5">
            <div className="text-[11px] font-medium uppercase tracking-wide text-ink-3">
              User Groups / Intervention Teams ({selectedGroups.length} selected)
            </div>
            <div className="grid gap-2 sm:grid-cols-2">
              {groups.map((g) => {
                const checked = selectedGroups.includes(g.name)
                const isRegionalMatch = Boolean(region && g.region === region)
                return (
                  <button
                    key={g.id}
                    type="button"
                    onClick={() => toggleGroup(g.name)}
                    className={cx(
                      'flex items-start justify-between gap-2 rounded-lg border p-2.5 text-left transition-all',
                      checked
                        ? 'border-accent bg-accent/15 text-ink shadow-sm'
                        : isRegionalMatch
                        ? 'border-accent/40 bg-page text-ink hover:border-accent'
                        : 'border-line bg-page text-ink-2 hover:border-edge'
                    )}
                  >
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-1.5 text-xs font-semibold">
                        <Icon name={checked ? 'checkCircle' : 'users'} size={14} className={checked ? 'text-accent' : 'text-ink-3'} />
                        <span>{g.name}</span>
                        {isRegionalMatch && <Badge tone="accent">Recommended</Badge>}
                      </div>
                      <p className="mt-0.5 text-[11px] text-ink-3">{g.description}</p>
                    </div>
                    <div className="shrink-0 text-right text-[10px] text-ink-3">
                      <div className="font-mono">{g.region}</div>
                      <div>{g.membersCount} members</div>
                    </div>
                  </button>
                )
              })}
            </div>
          </div>

          {/* Individual Users Selector */}
          <div className="space-y-2 border-t border-line pt-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-[11px] font-medium uppercase tracking-wide text-ink-3">
                Individual Users ({selectedUsers.length} selected)
              </div>
              <Segmented<'ALL' | 'FIELD' | 'DISPATCH' | 'ADMIN'>
                size="sm"
                value={userRoleFilter}
                onChange={setUserRoleFilter}
                options={[
                  { value: 'ALL', label: 'All Roles' },
                  { value: 'FIELD', label: 'FIELD' },
                  { value: 'DISPATCH', label: 'DISPATCH' },
                  { value: 'ADMIN', label: 'ADMIN' },
                ]}
              />
            </div>

            <div className="grid gap-2 sm:grid-cols-2 md:grid-cols-3">
              {filteredUsers.map((u) => {
                const checked = selectedUsers.includes(u.username)
                return (
                  <button
                    key={u.username}
                    type="button"
                    onClick={() => toggleUser(u.username)}
                    className={cx(
                      'flex items-center justify-between gap-2 rounded-lg border px-2.5 py-2 text-left text-xs transition-colors',
                      checked
                        ? 'border-good/60 bg-good/12 text-ink'
                        : 'border-line bg-page text-ink-2 hover:border-edge hover:text-ink'
                    )}
                  >
                    <div className="min-w-0">
                      <div className="flex items-center gap-1.5 font-mono font-medium">
                        <Icon name={checked ? 'check' : 'user'} size={13} className={checked ? 'text-[#7fe07f]' : 'text-ink-3'} />
                        <span className="truncate">{u.username}</span>
                      </div>
                      <div className="truncate text-[10px] text-ink-3">{u.specialty}</div>
                    </div>
                    <Badge tone={u.role === 'FIELD' ? 'good' : u.role === 'DISPATCH' ? 'accent' : 'warn'}>
                      {u.role}
                    </Badge>
                  </button>
                )
              })}
            </div>

            {/* Custom user / callsign input */}
            <div className="flex gap-2 pt-1">
              <input
                className={inputClass}
                placeholder="Or assign to another username / field callsign (e.g. echipa_mobil_4)…"
                value={customUser}
                onChange={(e) => setCustomUser(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') {
                    e.preventDefault()
                    addCustomUser()
                  }
                }}
              />
              <Button variant="secondary" icon="user" onClick={addCustomUser} disabled={!customUser.trim()}>
                Add User
              </Button>
            </div>
          </div>
        </div>

        {/* Step 3: Verification Checklist & Dispatch Resolution Notes */}
        <div className="space-y-3 rounded-xl border border-line bg-card-2/50 p-3.5">
          <div className="text-xs font-semibold text-ink">2. Notes for the team</div>

          <div className="grid gap-2 sm:grid-cols-2">
            {CHECKLIST_ITEMS.map((item) => {
              const checked = checklist.includes(item)
              return (
                <label
                  key={item}
                  className={cx(
                    'flex cursor-pointer items-center gap-2 rounded-lg border px-2.5 py-2 text-xs transition-colors',
                    checked ? 'border-accent/50 bg-accent/10 text-ink' : 'border-line bg-page text-ink-2'
                  )}
                >
                  <input
                    type="checkbox"
                    checked={checked}
                    onChange={() => toggleChecklist(item)}
                    className="h-3.5 w-3.5 accent-[var(--accent)]"
                  />
                  <span>{item}</span>
                </label>
              )
            })}
          </div>

          <div className="space-y-1.5">
            <span className="text-[11px] uppercase tracking-wide text-ink-3">Quick resolution note templates</span>
            <div className="flex flex-wrap gap-1.5">
              <Button
                className="h-6 px-2 text-[11px]"
                onClick={() =>
                  setNotes(
                    `Tichet evaluat și alocat către ${[...selectedGroups, ...selectedUsers].join(', ') || 'echipa din teren'}. S-a dispus verificarea în stație/tronson și încărcarea înregistrărilor de defect (COMTRADE / video dronă).`
                  )
                }
              >
                🛠️ Intervenție echipă teren
              </Button>
              <Button
                className="h-6 px-2 text-[11px]"
                onClick={() =>
                  setNotes(
                    `Echipa UAV și brigada PRAM au fost alocate pentru inspecția liniei 110kV și analiza declanșării protecției de distanță.`
                  )
                }
              >
                🚁 Inspecție Dronă + PRAM
              </Button>
              <Button
                className="h-6 px-2 text-[11px]"
                onClick={() =>
                  setNotes(
                    `Brigada Contorizare & Antifraudă a preluat verificarea contoarelor inteligente raportate cu anomalii EN 50160 / suspiciune fraudă.`
                  )
                }
              >
                📟 Verificare contoare / EN 50160
              </Button>
              <Button
                className="h-6 px-2 text-[11px]"
                onClick={() =>
                  setNotes(
                    `Manevre SCADA efectuate din dispecerat pentru reechilibrarea sarcinii pe transformator; monitorizare atribuită turei operative.`
                  )
                }
              >
                ⚡ Manevră SCADA & Reechilibrare
              </Button>
            </div>
          </div>

          <Field label="Instructions for the team">
            <textarea
              className={cx(inputClass, 'min-h-[84px] py-2')}
              placeholder="Provide detailed instructions for the assigned user(s)/group(s) and document how the ticket is resolved…"
              value={notes}
              onChange={(e) => setNotes(e.target.value)}
            />
          </Field>
        </div>

        <ErrorNote>{error}</ErrorNote>

        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-line pt-3">
          <div className="text-xs text-ink-3">
            Assigning to <strong>{selectedGroups.length}</strong> group(s) and <strong>{selectedUsers.length}</strong> user(s) · Priority <strong>{priority}</strong> · SLA <strong>{sla}</strong>
          </div>
          <div className="flex gap-2">
            <Button variant="ghost" onClick={onClose}>
              Cancel
            </Button>
            <Button
              type="submit"
              variant="primary"
              icon={resolveNow ? 'checkCircle' : 'users'}
              busy={busy}
              disabled={totalAssignees === 0}
            >
              {resolveNow ? 'Assign and solve' : 'Assign'}
            </Button>
          </div>
        </div>
      </form>
    </Modal>
  )
}

function computeRecommendedAssignees(
  a: Alert,
  region: string | undefined,
  groups: AssigneeGroup[],
  users: AssigneeUser[]
): { groups: string[]; users: string[] } {
  const recGroups: string[] = []
  const recUsers: string[] = []

  if (region) {
    const regGroup = groups.find((g) => g.region.toLowerCase() === region.toLowerCase())
    if (regGroup) recGroups.push(regGroup.name)
    const regUser = users.find((u) => u.region.toLowerCase() === region.toLowerCase() && u.role === 'FIELD')
    if (regUser) recUsers.push(regUser.username)
  }

  if (a.rule === 'GRID_TAMPER' || a.rule === 'GRID_VOLTAGE' || a.rule === 'GRID_CONSUMPTION_SPIKE') {
    const meterGrp = groups.find((g) => g.id === 'grp-smart-meter')
    if (meterGrp && !recGroups.includes(meterGrp.name)) recGroups.push(meterGrp.name)
  } else if (a.rule === 'GRID_FAULT_CLUSTER' || a.title.toLowerCase().includes('110kv') || a.title.toLowerCase().includes('dron')) {
    const uavGrp = groups.find((g) => g.id === 'grp-uav-drone')
    if (uavGrp && !recGroups.includes(uavGrp.name)) recGroups.push(uavGrp.name)
    const uavUser = users.find((u) => u.username.includes('drona'))
    if (uavUser && !recUsers.includes(uavUser.username)) recUsers.push(uavUser.username)
  } else if (a.rule === 'FAULT_LATENCY' || a.rule === 'GRID_OVERCURRENT') {
    const pramGrp = groups.find((g) => g.id === 'grp-pram-relays')
    if (pramGrp && !recGroups.includes(pramGrp.name)) recGroups.push(pramGrp.name)
  } else if (a.rule === 'STORAGE_DOWN' || a.rule === 'FAILOVER' || a.rule === 'METER_INGEST_STOPPED') {
    const adminGrp = groups.find((g) => g.id === 'grp-platform-admin')
    if (adminGrp && !recGroups.includes(adminGrp.name)) recGroups.push(adminGrp.name)
  }

  if (recGroups.length === 0 && groups.length > 0) {
    recGroups.push(groups[0].name)
  }
  return { groups: recGroups, users: recUsers }
}
