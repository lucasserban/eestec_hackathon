import { useEffect, useMemo, useState } from 'react'
import { api, errorMessage } from '../api'
import { ManualAlertModal } from '../App'
import { usePoll } from '../hooks'
import type { Alert, AlertTicket, AssigneeGroup, AssigneeUser, AssigneesResponse, Overview } from '../types'
import { REGIONS } from '../types'
import { ago, dateTime, num } from '../format'
import { Badge, Button, Card, Empty, ErrorNote, Field, Modal, Segmented, Stat, cx, inputClass } from '../components/ui'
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

export function AlertsTab({ overview, version = 0, onChanged }: { overview?: Overview; version?: number; onChanged?: () => void }) {
  const [view, setView] = useState<ViewFilter>('active')
  const [severityFilter, setSeverityFilter] = useState<SeverityFilter>('ALL')
  const [regionFilter, setRegionFilter] = useState<string>('ALL')
  const [assigneeFilter, setAssigneeFilter] = useState<string>('ALL')
  const [search, setSearch] = useState('')
  const [manualOpen, setManualOpen] = useState(false)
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

  return (
    <div className="space-y-6 md:space-y-8">
      {/* Header */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div className="flex items-center gap-2.5">
            <h1 className="text-base font-semibold text-ink">Business Alerts & Dispatch Ticketing</h1>
            <Badge tone="accent" icon="shieldAlert">DISPATCH CONSOLE</Badge>
          </div>
          <p className="mt-0.5 text-xs text-ink-3">
            Assess grid & platform incidents, assign tasks to field users or intervention groups, and track ticket resolution.
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button variant="ghost" icon="refresh" onClick={refreshAll}>
            Refresh
          </Button>
          <Button variant="primary" icon="alert" onClick={() => setManualOpen(true)}>
            + Trigger Manual Alert
          </Button>
        </div>
      </div>

      <ManualAlertModal open={manualOpen} onClose={() => setManualOpen(false)} onCreated={refreshAll} />

      {alertsPoll.error && <ErrorNote>{alertsPoll.error}</ErrorNote>}

      {/* KPI Summary Strip */}
      <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
        <Stat
          label="Open Active Alerts"
          value={num(stats.activeCount)}
          tone={stats.activeCount > 0 ? 'warn' : 'good'}
          hint={`${stats.unassignedCount} unassigned · ${stats.assignedCount} assigned`}
        />
        <Stat
          label="Critical Severity (P1)"
          value={num(stats.criticalCount)}
          tone={stats.criticalCount > 0 ? 'crit' : 'good'}
          hint={stats.criticalCount > 0 ? 'Immediate dispatch required' : 'No P1 critical incidents'}
        />
        <Stat
          label="Assigned / In Progress"
          value={num(stats.assignedCount)}
          tone={stats.assignedCount > 0 ? 'warn' : undefined}
          hint="Active tasks with crews/users"
        />
        <Stat
          label="Resolved Tickets"
          value={num(stats.resolvedCount)}
          tone="good"
          hint="Assessed, assigned & closed"
        />
      </div>

      {/* Team & User Assignment Roster Bar */}
      <Card
        title="Intervention Groups & Operator Workload"
        subtitle="Click any group or user badge to filter tickets assigned to them"
        actions={
          assigneeFilter !== 'ALL' && (
            <Button variant="ghost" className="h-6 px-2 text-xs" onClick={() => setAssigneeFilter('ALL')}>
              Clear assignee filter ({assigneeFilter}) ×
            </Button>
          )
        }
      >
        <div className="space-y-3">
          <div>
            <div className="mb-1.5 text-[11px] uppercase tracking-wide text-ink-3">User Groups / Intervention Teams</div>
            <div className="flex flex-wrap gap-2">
              {groups.map((g) => {
                const counts = workload.groupCounts[g.name] ?? { active: 0, resolved: 0 }
                const selected = assigneeFilter === g.name
                return (
                  <button
                    key={g.id}
                    type="button"
                    onClick={() => setAssigneeFilter(selected ? 'ALL' : g.name)}
                    title={g.description}
                    className={cx(
                      'inline-flex items-center gap-2 rounded-lg border px-2.5 py-1.5 text-left text-xs transition-colors',
                      selected
                        ? 'border-accent bg-accent/15 text-ink'
                        : counts.active > 0
                        ? 'border-warn/50 bg-warn/8 text-ink hover:border-warn'
                        : 'border-line bg-card-2 text-ink-2 hover:border-edge hover:text-ink'
                    )}
                  >
                    <Icon name="users" size={14} className={selected || counts.active > 0 ? 'text-accent' : 'text-ink-3'} />
                    <span className="font-medium">{g.name}</span>
                    <span className="rounded bg-page px-1.5 py-0.5 font-mono text-[10px] text-ink-3">
                      {g.region}
                    </span>
                    {(counts.active > 0 || counts.resolved > 0) && (
                      <span className="inline-flex items-center gap-1 text-[10px]">
                        {counts.active > 0 && <Badge tone="warn">{counts.active} open</Badge>}
                        {counts.resolved > 0 && <Badge tone="good">{counts.resolved} done</Badge>}
                      </span>
                    )}
                  </button>
                )
              })}
            </div>
          </div>

          <div className="border-t border-line pt-2.5">
            <div className="mb-1.5 text-[11px] uppercase tracking-wide text-ink-3">Individual Users / Field Operators</div>
            <div className="flex flex-wrap gap-1.5">
              {users.map((u) => {
                const counts = workload.userCounts[u.username] ?? { active: 0, resolved: 0 }
                const selected = assigneeFilter === u.username
                return (
                  <button
                    key={u.username}
                    type="button"
                    onClick={() => setAssigneeFilter(selected ? 'ALL' : u.username)}
                    title={`${u.specialty} (${u.role} · ${u.region})`}
                    className={cx(
                      'inline-flex items-center gap-1.5 rounded-md border px-2 py-1 text-xs transition-colors',
                      selected
                        ? 'border-accent bg-accent/15 text-ink'
                        : counts.active > 0
                        ? 'border-warn/50 bg-warn/8 text-ink'
                        : 'border-line bg-card-2 text-ink-2 hover:border-edge hover:text-ink'
                    )}
                  >
                    <Icon name="user" size={12} className="text-ink-3" />
                    <span className="font-mono text-[11px]">{u.username}</span>
                    <span className="text-[10px] text-ink-3">({u.role})</span>
                    {counts.active > 0 && <span className="rounded-full bg-warn/20 px-1.5 text-[10px] font-semibold text-warn">{counts.active}</span>}
                    {counts.resolved > 0 && <span className="rounded-full bg-good/20 px-1.5 text-[10px] font-semibold text-[#7fe07f]">✓{counts.resolved}</span>}
                  </button>
                )
              })}
            </div>
          </div>
        </div>
      </Card>

      {/* Filter & Search Toolbar */}
      <div className="flex flex-wrap items-center gap-3 rounded-xl border border-line bg-card p-3">
        <Segmented<ViewFilter>
          value={view}
          onChange={setView}
          options={[
            { value: 'active', label: `Active Queue (${stats.activeCount})` },
            { value: 'assigned', label: `In Progress (${stats.assignedCount})` },
            { value: 'resolved', label: `Resolved (${stats.resolvedCount})` },
            { value: 'all', label: `All (${allAlerts.length})` },
          ]}
        />
        <Segmented<SeverityFilter>
          size="sm"
          value={severityFilter}
          onChange={setSeverityFilter}
          options={[
            { value: 'ALL', label: 'All Severities' },
            { value: 'CRITICAL', label: 'Critical' },
            { value: 'WARNING', label: 'Warning' },
            { value: 'INFO', label: 'Info' },
          ]}
        />
        <select
          className={cx(inputClass, 'w-auto min-w-[140px]')}
          value={regionFilter}
          onChange={(e) => setRegionFilter(e.target.value)}
          aria-label="Filter by region"
        >
          <option value="ALL">All Regions & Scopes</option>
          {REGIONS.map((r) => (
            <option key={r} value={r}>
              Region: {r}
            </option>
          ))}
          <option value="PLATFORM">Platform / Global</option>
        </select>
        <div className="relative min-w-[220px] flex-1">
          <input
            className={inputClass}
            placeholder="Search ticket #TKT, title, meter ID, rule, or assigned user/group…"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
        </div>
      </div>

      {/* Ticket Cards List */}
      {filtered.length === 0 ? (
        <Empty>
          {view === 'active'
            ? 'No active alerts matching your filters — all business and grid guarantees are currently met.'
            : 'No tickets match the current filter criteria.'}
        </Empty>
      ) : (
        <div className="space-y-3.5">
          {filtered.map((a) => (
            <TicketCard
              key={a.id}
              alert={a}
              onAck={async () => {
                await api(`/api/v1/alerts/${a.id}/ack`, { method: 'POST' })
                refreshAll()
              }}
              onOpenModal={(defaultResolve) => setModalTarget({ alert: a, defaultResolve })}
              onSelectAssignee={(name) => setAssigneeFilter((cur) => (cur === name ? 'ALL' : name))}
            />
          ))}
        </div>
      )}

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

function TicketCard({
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

  // Extract technical telemetry entries (excluding ticket metadata keys)
  const telemetryEntries = Object.entries(a.details ?? {}).filter(([k, v]) => !INTERNAL_DETAIL_KEYS.has(k) && v !== null && v !== undefined)

  const priorityTone = (p?: Priority) => {
    if (p === 'P1') return 'crit'
    if (p === 'P2') return 'warn'
    if (p === 'P3') return 'accent'
    return 'neutral'
  }

  return (
    <article
      className={cx(
        'rounded-xl border p-4 transition-all md:p-5',
        isResolved
          ? 'border-line bg-card/80'
          : a.severity === 'CRITICAL'
          ? 'border-crit/60 bg-crit/8 shadow-sm'
          : 'border-warn/45 bg-warn/6'
      )}
    >
      {/* Top Badge Row */}
      <div className="flex flex-wrap items-center gap-2">
        <span className="rounded-md border border-edge bg-page px-2 py-0.5 font-mono text-xs font-semibold text-ink">
          #TKT-{String(a.id).padStart(4, '0')}
        </span>

        <Badge
          tone={isResolved ? 'good' : a.severity === 'CRITICAL' ? 'crit' : a.severity === 'WARNING' ? 'warn' : 'accent'}
          icon={isResolved ? 'checkCircle' : a.severity === 'CRITICAL' ? 'shieldAlert' : 'alert'}
        >
          {isResolved ? 'RESOLVED' : a.severity}
        </Badge>

        {!isResolved && (
          <Badge
            tone={isAssigned ? 'accent' : a.acknowledgedAt ? 'warn' : 'crit'}
            icon={isAssigned ? 'users' : a.acknowledgedAt ? 'clock' : 'alert'}
          >
            {isAssigned ? 'ASSIGNED · IN PROGRESS' : a.acknowledgedAt ? 'ACKNOWLEDGED' : 'UNASSIGNED'}
          </Badge>
        )}

        {ticket?.priority && (
          <Badge tone={priorityTone(ticket.priority)}>
            Priority {ticket.priority}
          </Badge>
        )}

        {region && (
          <Badge tone="neutral" icon="map">
            {region}
          </Badge>
        )}

        <span className="rounded border border-line bg-card-2 px-2 py-0.5 font-mono text-[11px] text-ink-3">
          {a.rule}
        </span>

        <div className="ml-auto flex flex-wrap items-center gap-2 text-xs text-ink-3">
          {a.occurrences > 1 && (
            <span className="rounded bg-card-2 px-1.5 py-0.5 font-mono text-[11px] text-ink-2">
              ×{a.occurrences} occurrences
            </span>
          )}
          <span title={`First seen: ${dateTime(a.firstSeen)} · Last seen: ${dateTime(a.lastSeen)}`}>
            last seen {ago(a.lastSeen)}
          </span>
        </div>
      </div>

      {/* Title & Message */}
      <div className="mt-2.5">
        <h3 className="text-sm font-semibold text-ink">{a.title}</h3>
        <p className="mt-1 text-xs leading-relaxed text-ink-2">{a.message}</p>
      </div>

      {/* Technical Telemetry / Context Pills */}
      {telemetryEntries.length > 0 && (
        <div className="mt-3 rounded-lg border border-line/80 bg-page/70 px-3 py-2">
          <div className="mb-1.5 text-[10px] font-semibold uppercase tracking-wider text-ink-3">
            Incident Telemetry & Evidence
          </div>
          <div className="flex flex-wrap gap-x-4 gap-y-1.5 text-xs">
            {telemetryEntries.map(([k, v]) => (
              <div key={k} className="inline-flex items-baseline gap-1.5">
                <span className="text-ink-3">{k}:</span>
                <span className="font-mono text-[11px] text-ink">
                  {Array.isArray(v) ? v.join(', ') : typeof v === 'object' ? JSON.stringify(v) : String(v)}
                </span>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* Task Assessment & Assignment Panel (when assessed/assigned or resolved) */}
      {ticket && (
        <div className="mt-3 rounded-lg border border-accent/35 bg-card-2/90 p-3">
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-line pb-2">
            <div className="flex items-center gap-2 text-xs font-semibold text-ink">
              <Icon name="clipboard" size={14} className="text-accent" />
              <span>Dispatch Assessment & Task Assignment</span>
            </div>
            <div className="flex flex-wrap items-center gap-2 text-[11px] text-ink-3">
              <span>SLA: <strong className="text-ink">{ticket.sla}</strong></span>
              <span>·</span>
              <span>Assessed by <strong className="text-ink-2">{ticket.assessedBy}</strong> ({ago(ticket.assessedAt)})</span>
              {ticket.resolvedBy && (
                <>
                  <span>·</span>
                  <span className="text-[#7fe07f]">Resolved by <strong>{ticket.resolvedBy}</strong></span>
                </>
              )}
            </div>
          </div>

          <div className="mt-2.5 grid gap-3 md:grid-cols-2">
            {/* Assigned Groups & Users */}
            <div className="space-y-2">
              <div className="text-[11px] text-ink-3">Assigned Intervention Groups & Users</div>
              <div className="flex flex-wrap gap-1.5">
                {ticket.assignedGroups.map((g) => (
                  <button
                    key={g}
                    type="button"
                    onClick={() => onSelectAssignee(g)}
                    className="inline-flex items-center gap-1.5 rounded-md border border-accent/50 bg-accent/12 px-2 py-1 text-xs font-medium text-ink hover:bg-accent/20"
                  >
                    <Icon name="users" size={12} className="text-accent" />
                    <span>{g}</span>
                  </button>
                ))}
                {ticket.assignedUsers.map((u) => (
                  <button
                    key={u}
                    type="button"
                    onClick={() => onSelectAssignee(u)}
                    className="inline-flex items-center gap-1.5 rounded-md border border-edge bg-page px-2 py-1 font-mono text-xs text-ink hover:border-accent/50"
                  >
                    <Icon name="user" size={12} className="text-ink-3" />
                    <span>{u}</span>
                  </button>
                ))}
                {ticket.assignedGroups.length === 0 && ticket.assignedUsers.length === 0 && (
                  <span className="text-xs text-ink-3">No specific user or group assigned</span>
                )}
              </div>
            </div>

            {/* Assignee acknowledgements */}
            {ticket.acceptedBy && Object.keys(ticket.acceptedBy).length > 0 && (
              <div className="md:col-span-2 flex flex-wrap items-center gap-1.5 text-[11px]">
                <span className="text-ink-3">Accepted by:</span>
                {Object.entries(ticket.acceptedBy).map(([u, at]) => (
                  <Badge key={u} tone="good" icon="checkCircle">{u} · {ago(at)}</Badge>
                ))}
              </div>
            )}

            {/* Assessment Category & Action Directive */}
            <div className="space-y-1 text-xs">
              <div>
                <span className="text-ink-3">Assessment: </span>
                <span className="font-medium text-ink">{ticket.assessmentCategory}</span>
              </div>
              <div>
                <span className="text-ink-3">Directive: </span>
                <span className="text-ink-2">{ticket.actionRequired}</span>
              </div>
            </div>
          </div>

          {ticket.notes && (
            <div className="mt-2.5 rounded border border-line bg-page px-3 py-2 text-xs text-ink-2">
              <span className="font-semibold text-ink">Dispatch Notes: </span>
              {ticket.notes}
            </div>
          )}

          {ticket.checklist.length > 0 && (
            <div className="mt-2 flex flex-wrap gap-2">
              {ticket.checklist.map((item) => (
                <span key={item} className="inline-flex items-center gap-1 text-[11px] text-ink-3">
                  <Icon name="check" size={12} className="text-[#7fe07f]" />
                  {item}
                </span>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Footer Metadata & Action Buttons */}
      <div className="mt-3 flex flex-wrap items-center justify-between gap-2 pt-1 text-xs text-ink-3">
        <div className="flex flex-wrap items-center gap-3">
          <span>First seen: {dateTime(a.firstSeen)}</span>
          {a.acknowledgedBy && (
            <span>
              Ack by <strong className="text-ink-2">{a.acknowledgedBy}</strong>
              {a.acknowledgedAt ? ` (${ago(a.acknowledgedAt)})` : ''}
            </span>
          )}
          {a.resolvedAt && (
            <span className="text-[#7fe07f]">
              Resolved at {dateTime(a.resolvedAt)}
            </span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {!isResolved ? (
            <>
              {!a.acknowledgedAt && (
                <Button
                  variant="ghost"
                  className="h-7 px-2.5 text-xs"
                  busy={ackBusy}
                  onClick={async () => {
                    setAckBusy(true)
                    try {
                      await onAck()
                    } finally {
                      setAckBusy(false)
                    }
                  }}
                >
                  Acknowledge
                </Button>
              )}
              <Button
                variant="secondary"
                icon="users"
                className="h-7 px-2.5 text-xs"
                onClick={() => onOpenModal(false)}
              >
                {isAssigned ? 'Reassign / Update Task' : 'Assign Task (In Progress)'}
              </Button>
              <Button
                variant="primary"
                icon="checkCircle"
                className="h-7 px-3 text-xs"
                onClick={() => onOpenModal(true)}
              >
                Assess & Resolve Ticket
              </Button>
            </>
          ) : (
            <Button
              variant="ghost"
              icon="clipboard"
              className="h-7 px-2.5 text-xs"
              onClick={() => onOpenModal(true)}
            >
              Edit Assessment / Assignees
            </Button>
          )}
        </div>
      </div>
    </article>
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
      title={`Dispatch Ticket #TKT-${String(a.id).padStart(4, '0')} — Assess, Assign & Resolve`}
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
              <span>Assess, Assign & Resolve Ticket</span>
            </div>
            <p className="text-[11px] text-ink-3">
              Assign the task to the selected user(s) or group(s), record the dispatch assessment, and mark the ticket as resolved.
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
              <span>Assign Task & Keep In Progress</span>
            </div>
            <p className="text-[11px] text-ink-3">
              Assign the task to user(s) or group(s) and acknowledge the ticket while keeping it open in the active dispatch queue.
            </p>
          </button>
        </div>

        {/* Step 1: Task Assessment & Priority */}
        <div className="space-y-3 rounded-xl border border-line bg-card-2/50 p-3.5">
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

        {/* Step 2: Assign to User Group(s) and/or Individual User(s) */}
        <div className="space-y-3.5 rounded-xl border border-line bg-card-2/50 p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <div className="text-xs font-semibold text-ink">
                2. Assign Task to User(s) or Group(s) of Users
              </div>
              <p className="text-[11px] text-ink-3">
                Select one or more intervention groups and/or individual operators to execute this task.
              </p>
            </div>
            <Button variant="secondary" icon="zap" className="h-7 px-2.5 text-xs" onClick={applyRecommendation}>
              Auto-Select Recommended Team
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
          <div className="text-xs font-semibold text-ink">3. Dispatch Verification Checklist & Resolution Notes</div>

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

          <Field label="Dispatch Assessment & Resolution Notes">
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
              {resolveNow ? 'Assign & Resolve Ticket' : 'Assign & Save In Progress'}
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
