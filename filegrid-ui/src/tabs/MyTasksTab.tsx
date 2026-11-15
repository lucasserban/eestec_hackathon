import { useEffect, useRef, useState } from 'react'
import { api, currentUser, errorMessage } from '../api'
import type { Alert, MyTask } from '../types'
import { ago, dateTime } from '../format'
import { Badge, Button, Empty, ErrorNote, Segmented, cx } from '../components/ui'
import { Icon } from '../components/icons'

type Filter = 'open' | 'done' | 'all'

/** Identifies one assignment event: a re-assignment (new assessedAt) notifies again. */
export function taskSignature(t: MyTask): string {
  return `${t.alert.id}:${t.alert.details?.ticket?.assessedAt ?? t.alert.lastSeen}`
}

export function openTaskCount(tasks: MyTask[] | undefined): number {
  return (tasks ?? []).filter((t) => !t.alert.resolvedAt).length
}

const priorityTone = (p?: string) => (p === 'P1' ? 'crit' : p === 'P2' ? 'warn' : p === 'P3' ? 'accent' : 'neutral')

export function MyTasksTab({ tasks, onChanged }: { tasks?: MyTask[]; onChanged: () => void }) {
  const [filter, setFilter] = useState<Filter>('open')
  const list = (tasks ?? []).filter((t) => (filter === 'all' ? true : filter === 'open' ? !t.alert.resolvedAt : Boolean(t.alert.resolvedAt)))
  const open = openTaskCount(tasks)

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div className="flex items-center gap-2.5">
            <h1 className="text-base font-semibold text-ink">My Tasks</h1>
            <Badge tone={open > 0 ? 'warn' : 'good'} icon="clipboard">{open} open</Badge>
          </div>
          <p className="mt-0.5 text-xs text-ink-3">
            Incident tickets dispatch assigned to <strong className="text-ink-2">{currentUser()}</strong> or to your intervention group. Updates appear live.
          </p>
        </div>
        <Segmented<Filter>
          value={filter}
          onChange={setFilter}
          options={[
            { value: 'open', label: `Open (${open})` },
            { value: 'done', label: `Done (${(tasks ?? []).length - open})` },
            { value: 'all', label: `All (${(tasks ?? []).length})` },
          ]}
        />
      </div>

      {list.length === 0 ? (
        <Empty>{filter === 'open' ? 'No open tasks — nothing is assigned to you right now.' : 'No tasks to show.'}</Empty>
      ) : (
        <div className="space-y-3.5">
          {list.map((t) => <TaskCard key={t.alert.id} task={t} onChanged={onChanged} />)}
        </div>
      )}
    </div>
  )
}

function TaskCard({ task, onChanged }: { task: MyTask; onChanged: () => void }) {
  const a: Alert = task.alert
  const ticket = a.details?.ticket
  const me = currentUser().toLowerCase()
  const accepted = Object.entries(ticket?.acceptedBy ?? {}).find(([u]) => u.toLowerCase() === me)
  const resolved = Boolean(a.resolvedAt)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const accept = async () => {
    setBusy(true)
    setError(null)
    try {
      await api(`/api/v1/alerts/${a.id}/accept`, { method: 'POST' })
      onChanged()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <article className={cx('rounded-xl border p-4 md:p-5', resolved ? 'border-line bg-card/80' : a.severity === 'CRITICAL' ? 'border-crit/60 bg-crit/8' : 'border-warn/45 bg-warn/6')}>
      <div className="flex flex-wrap items-center gap-2">
        <span className="rounded-md border border-edge bg-page px-2 py-0.5 font-mono text-xs font-semibold text-ink">#TKT-{String(a.id).padStart(4, '0')}</span>
        <Badge tone={resolved ? 'good' : a.severity === 'CRITICAL' ? 'crit' : 'warn'} icon={resolved ? 'checkCircle' : 'alert'}>{resolved ? 'RESOLVED' : a.severity}</Badge>
        {ticket?.priority && <Badge tone={priorityTone(ticket.priority)}>Priority {ticket.priority}</Badge>}
        {ticket?.sla && !resolved && <Badge tone="neutral" icon="clock">SLA {ticket.sla}</Badge>}
        {task.via.map((v) => <Badge key={v} tone="accent" icon="users">{v === 'direct' ? 'assigned to you' : v}</Badge>)}
        <span className="ml-auto text-xs text-ink-3">assigned {ago(ticket?.assessedAt ?? a.lastSeen)} by {ticket?.assessedBy ?? 'dispatch'}</span>
      </div>

      <h3 className="mt-2.5 text-sm font-semibold text-ink">{a.title}</h3>
      <p className="mt-1 text-xs leading-relaxed text-ink-2">{a.message}</p>

      {ticket && (
        <div className="mt-3 space-y-2 rounded-lg border border-accent/35 bg-card-2/90 p-3 text-xs">
          <div><span className="text-ink-3">Required action: </span><span className="font-medium text-ink">{ticket.actionRequired}</span></div>
          <div><span className="text-ink-3">Assessment: </span><span className="text-ink-2">{ticket.assessmentCategory}</span></div>
          {ticket.notes && <div className="rounded border border-line bg-page px-3 py-2 text-ink-2"><span className="font-semibold text-ink">Dispatch notes: </span>{ticket.notes}</div>}
          {ticket.checklist?.length > 0 && (
            <div className="flex flex-wrap gap-2">
              {ticket.checklist.map((c) => <span key={c} className="inline-flex items-center gap-1 text-[11px] text-ink-3"><Icon name="check" size={12} className="text-[#7fe07f]" />{c}</span>)}
            </div>
          )}
          {(ticket.assignedUsers.length > 0 || ticket.assignedGroups.length > 0) && (
            <div className="text-[11px] text-ink-3">Team: {[...ticket.assignedGroups, ...ticket.assignedUsers].join(', ')}</div>
          )}
        </div>
      )}

      <ErrorNote>{error}</ErrorNote>
      <div className="mt-3 flex flex-wrap items-center justify-between gap-2 text-xs text-ink-3">
        <span>{resolved ? `Resolved ${dateTime(a.resolvedAt!)}` : `First seen ${dateTime(a.firstSeen)}`}</span>
        {!resolved && (accepted
          ? <Badge tone="good" icon="checkCircle">You accepted this task {ago(accepted[1])}</Badge>
          : <Button variant="primary" icon="check" busy={busy} className="h-7 px-3 text-xs" onClick={accept}>Accept task</Button>)}
      </div>
    </article>
  )
}

/** Pop-up shown the moment a ticket is (re)assigned to the signed-in user. */
export function TaskToast({ tasks, onOpen }: { tasks?: MyTask[]; onOpen: () => void }) {
  const key = `filegrid.seenTasks.${currentUser()}`
  const seen = useRef<Set<string> | null>(null)
  const [current, setCurrent] = useState<MyTask | null>(null)
  const [visible, setVisible] = useState(false)

  useEffect(() => {
    if (!tasks) return
    if (!seen.current) {
      try { seen.current = new Set(JSON.parse(localStorage.getItem(key) ?? '[]') as string[]) } catch { seen.current = new Set() }
    }
    let fresh: MyTask | null = null
    for (const t of tasks) {
      if (t.alert.resolvedAt) continue
      const sig = taskSignature(t)
      if (!seen.current.has(sig)) {
        seen.current.add(sig)
        fresh = t
      }
    }
    if (fresh) {
      try { localStorage.setItem(key, JSON.stringify([...seen.current].slice(-200))) } catch { /* ignore */ }
      setCurrent(fresh)
      requestAnimationFrame(() => requestAnimationFrame(() => setVisible(true)))
    }
  }, [tasks, key])

  useEffect(() => {
    if (!current) return
    const h = window.setTimeout(() => setVisible(false), 12000)
    const r = window.setTimeout(() => setCurrent(null), 12350)
    return () => { window.clearTimeout(h); window.clearTimeout(r) }
  }, [current])

  if (!current) return null
  const close = () => { setVisible(false); window.setTimeout(() => setCurrent(null), 300) }
  const ticket = current.alert.details?.ticket
  return (
    <div role="alert" onClick={() => { close(); onOpen() }}
         className={cx('fixed top-36 right-5 z-50 w-72 cursor-pointer rounded-xl border border-accent/70 bg-[#10202b]/95 p-3 shadow-2xl backdrop-blur-md transition-all duration-300 ease-out',
           visible ? 'translate-x-0 opacity-100' : 'translate-x-[120%] opacity-0 pointer-events-none')}>
      <div className="flex items-center justify-between gap-2">
        <Badge tone="accent" icon="clipboard">NEW TASK ASSIGNED</Badge>
        <button type="button" aria-label="Close" onClick={(e) => { e.stopPropagation(); close() }}
                className="flex h-5 w-5 items-center justify-center rounded-md text-ink-3 hover:bg-white/10 hover:text-ink"><Icon name="x" size={13} /></button>
      </div>
      <div className="mt-1.5 truncate text-xs font-semibold text-ink">{current.alert.title}</div>
      <p className="mt-0.5 line-clamp-2 text-[11px] text-ink-2">{ticket?.actionRequired ?? current.alert.message}</p>
      <div className="mt-1.5 text-[10px] font-medium text-accent">
        {ticket?.priority ? `Priority ${ticket.priority} · ` : ''}Open My Tasks →
      </div>
    </div>
  )
}
