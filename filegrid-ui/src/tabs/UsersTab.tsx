import { useState } from 'react'
import { api, currentUser, errorMessage } from '../api'
import { usePoll } from '../hooks'
import { Badge, Button, Card, ErrorNote, Field, Td, Th, inputClass } from '../components/ui'
import { ago } from '../format'

interface UserRow {
  username: string
  role: 'FIELD' | 'DISPATCH' | 'ADMIN' | 'USER'
  enabled: boolean
  createdAt: string
  createdBy: string
}

const ROLE_DESCRIPTION: Record<string, string> = {
  FIELD: 'Field crew (Mobile UI): easy upload for Fault Records & Drone Videos only. No Observability access.',
  DISPATCH: 'Dispatch operator: priority access to all stored files, Business Alerts & ticket resolution (assigning tasks to users/groups), and Business & Grid.',
  ADMIN: 'Administrator: full access to everything (Observability, Policies, Chaos, Simulator, Users & role management).',
}

export function UsersTab() {
  const users = usePoll<UserRow[]>('/api/v1/users', 10000)
  const me = currentUser()
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [role, setRole] = useState<'FIELD' | 'DISPATCH' | 'ADMIN'>('FIELD')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)

  const run = async (fn: () => Promise<unknown>, ok: string) => {
    setError(null)
    setNotice(null)
    try {
      await fn()
      setNotice(ok)
      users.refresh()
    } catch (e) {
      setError(errorMessage(e))
    }
  }

  const create = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    await run(async () => {
      await api('/api/v1/users', { json: { username, password, role } })
      setUsername('')
      setPassword('')
    }, `User "${username}" created as ${role}`)
    setBusy(false)
  }

  return (
    <div className="grid gap-5 md:gap-7 lg:grid-cols-[360px_1fr]">
      <Card title="New user" subtitle="Only ADMIN can create users and assign roles (FIELD, DISPATCH, ADMIN).">
        <form onSubmit={create} className="space-y-3">
          <Field label="Username">
            <input className={inputClass} placeholder="e.g. teren_dobrogea or dispecer1" value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="off" />
          </Field>
          <Field label="Password" hint="At least 8 characters">
            <input className={inputClass} type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" />
          </Field>
          <Field label="Role">
            <select className={inputClass} value={role} onChange={(e) => setRole(e.target.value as 'FIELD' | 'DISPATCH' | 'ADMIN')}>
              <option value="FIELD">FIELD — Field Technician (Mobile Upload)</option>
              <option value="DISPATCH">DISPATCH — Grid Dispatch Operator</option>
              <option value="ADMIN">ADMIN — Full Administrator</option>
            </select>
          </Field>
          <p className="rounded-md border border-line bg-card-2 px-3 py-2 text-[11px] leading-relaxed text-ink-2">
            {ROLE_DESCRIPTION[role]}
          </p>
          <ErrorNote>{error}</ErrorNote>
          {notice && <p className="text-xs text-good">{notice}</p>}
          <Button type="submit" variant="primary" busy={busy} className="w-full" disabled={!username || !password}>Create user</Button>
        </form>
      </Card>

      <Card title="Users & Role Assignment" subtitle="Change roles, reset passwords or disable accounts live. Bootstrap admin (.env) is always active." pad={false}>
        <table className="w-full text-left text-xs">
          <thead>
            <tr><Th>User</Th><Th>Role</Th><Th>Permissions</Th><Th>Status</Th><Th>Created</Th><Th>Actions</Th></tr>
          </thead>
          <tbody>
            {(users.data ?? []).map((u) => {
              const normRole = u.role === 'USER' ? 'FIELD' : u.role
              return (
                <tr key={u.username} className="border-t border-line">
                  <Td mono>{u.username}</Td>
                  <Td>
                    {u.username.toLowerCase() !== me.toLowerCase() ? (
                      <select
                        className="h-7 rounded-md border border-edge bg-page px-2 text-xs font-medium text-ink"
                        value={normRole}
                        onChange={(e) => {
                          const newRole = e.target.value
                          void run(() => api(`/api/v1/users/${encodeURIComponent(u.username)}/role`, { method: 'PUT', json: { role: newRole } }), `Role for ${u.username} updated to ${newRole}`)
                        }}
                      >
                        <option value="FIELD">FIELD</option>
                        <option value="DISPATCH">DISPATCH</option>
                        <option value="ADMIN">ADMIN</option>
                      </select>
                    ) : (
                      <Badge tone="warn">{normRole}</Badge>
                    )}
                  </Td>
                  <Td className="text-[11px] text-ink-3">
                    {normRole === 'ADMIN' ? 'All tabs + Observability + Users & Policies' : normRole === 'DISPATCH' ? 'Files + Business Alerts & Tickets + Grid' : 'Mobile Upload (Faults & Drone Videos)'}
                  </Td>
                  <Td><Badge tone={u.enabled ? 'good' : 'crit'}>{u.enabled ? 'active' : 'disabled'}</Badge></Td>
                  <Td>{ago(u.createdAt)} · {u.createdBy}</Td>
                  <Td>
                    <div className="flex gap-1.5">
                      <Button variant="ghost" className="h-6 px-2" onClick={() => {
                        const p = window.prompt(`New password for ${u.username} (min 8 chars)`)
                        if (p) void run(() => api(`/api/v1/users/${encodeURIComponent(u.username)}/password`, { method: 'PUT', json: { password: p } }), `Password changed for ${u.username}`)
                      }}>Reset password</Button>
                      {u.username.toLowerCase() !== me.toLowerCase() && (
                        <>
                          <Button variant="ghost" className="h-6 px-2" onClick={() =>
                            run(() => api(`/api/v1/users/${encodeURIComponent(u.username)}/enabled`, { method: 'PUT', json: { enabled: !u.enabled } }), `${u.username} ${u.enabled ? 'disabled' : 'enabled'}`)}>
                            {u.enabled ? 'Disable' : 'Enable'}
                          </Button>
                          <Button variant="ghost" className="h-6 px-2" onClick={() => {
                            if (window.confirm(`Delete user ${u.username}?`)) void run(() => api(`/api/v1/users/${encodeURIComponent(u.username)}`, { method: 'DELETE' }), `${u.username} deleted`)
                          }}>Delete</Button>
                        </>
                      )}
                    </div>
                  </Td>
                </tr>
              )
            })}
            {(users.data ?? []).length === 0 && (
              <tr><td colSpan={6} className="px-3 py-6 text-center text-ink-3">No users yet — create FIELD, DISPATCH or ADMIN accounts on the left.</td></tr>
            )}
          </tbody>
        </table>
      </Card>
    </div>
  )
}
