import { useState } from 'react'
import { api, currentUser, errorMessage } from '../api'
import { usePoll } from '../hooks'
import { Badge, Button, Card, ErrorNote, Field, Td, Th, inputClass } from '../components/ui'
import { ago } from '../format'

interface UserRow {
  username: string
  role: 'USER' | 'ADMIN'
  enabled: boolean
  createdAt: string
  createdBy: string
}

export function UsersTab() {
  const users = usePoll<UserRow[]>('/api/v1/users', 10000)
  const me = currentUser()
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [role, setRole] = useState<'USER' | 'ADMIN'>('USER')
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
    <div className="grid gap-4 lg:grid-cols-[360px_1fr]">
      <Card title="New user" subtitle="USER: upload, search, download, verify. ADMIN: everything, including policies, chaos and users.">
        <form onSubmit={create} className="space-y-3">
          <Field label="Username">
            <input className={inputClass} value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="off" />
          </Field>
          <Field label="Password" hint="At least 8 characters">
            <input className={inputClass} type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" />
          </Field>
          <Field label="Role">
            <select className={inputClass} value={role} onChange={(e) => setRole(e.target.value as 'USER' | 'ADMIN')}>
              <option value="USER">USER</option>
              <option value="ADMIN">ADMIN</option>
            </select>
          </Field>
          <ErrorNote>{error}</ErrorNote>
          {notice && <p className="text-xs text-good">{notice}</p>}
          <Button type="submit" variant="primary" busy={busy} className="w-full" disabled={!username || !password}>Create user</Button>
        </form>
      </Card>

      <Card title="Users" subtitle="The bootstrap admin from .env is not listed here." pad={false}>
        <table className="w-full text-left text-xs">
          <thead>
            <tr><Th>User</Th><Th>Role</Th><Th>Status</Th><Th>Created</Th><Th>Actions</Th></tr>
          </thead>
          <tbody>
            {(users.data ?? []).map((u) => (
              <tr key={u.username} className="border-t border-line">
                <Td mono>{u.username}</Td>
                <Td><Badge tone={u.role === 'ADMIN' ? 'warn' : 'neutral'}>{u.role}</Badge></Td>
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
            ))}
            {(users.data ?? []).length === 0 && (
              <tr><td colSpan={5} className="px-3 py-6 text-center text-ink-3">No users yet — create the first one on the left.</td></tr>
            )}
          </tbody>
        </table>
      </Card>
    </div>
  )
}
