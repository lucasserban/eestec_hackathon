// Thin fetch wrapper: bearer token, RFC 7807 problem parsing, trace ids.

const TOKEN_KEY = 'filegrid.token'

function safeGet(key: string): string | null {
  try {
    return sessionStorage.getItem(key)
  } catch {
    return null
  }
}

function safeSet(key: string, value: string | null) {
  try {
    if (value === null) sessionStorage.removeItem(key)
    else sessionStorage.setItem(key, value)
  } catch {
    /* storage unavailable (private mode) — token stays in memory */
  }
}

let token: string | null = safeGet(TOKEN_KEY)

export function getToken() {
  return token
}

export function setToken(t: string | null) {
  token = t
  safeSet(TOKEN_KEY, t)
}

/** Roles from the JWT payload. UI hint only — the API enforces permissions. */
export function getRoles(): string[] {
  if (!token) return []
  try {
    const payload = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')
    const claims = JSON.parse(atob(payload)) as { roles?: string[] }
    return claims.roles ?? []
  } catch {
    return []
  }
}

export type AppRole = 'ADMIN' | 'DISPATCH' | 'FIELD'

export function currentRole(): AppRole {
  const roles = getRoles()
  if (roles.includes('ADMIN')) return 'ADMIN'
  if (roles.includes('DISPATCH')) return 'DISPATCH'
  return 'FIELD'
}

export function isAdmin(): boolean {
  return currentRole() === 'ADMIN'
}

export function isDispatch(): boolean {
  return currentRole() === 'DISPATCH'
}

export function isField(): boolean {
  return currentRole() === 'FIELD'
}

export function canViewObservability(): boolean {
  return currentRole() === 'ADMIN'
}

export function canManageAlerts(): boolean {
  const r = currentRole()
  return r === 'ADMIN' || r === 'DISPATCH'
}

export function currentUser(): string {
  if (!token) return ''
  try {
    const payload = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')
    return (JSON.parse(atob(payload)) as { sub?: string }).sub ?? ''
  } catch {
    return ''
  }
}

export class ApiError extends Error {
  status: number
  code?: string
  details?: Record<string, unknown>
  traceId?: string

  constructor(status: number, message: string, code?: string, details?: Record<string, unknown>, traceId?: string) {
    super(message)
    this.status = status
    this.code = code
    this.details = details
    this.traceId = traceId
  }
}

export interface RequestOptions {
  method?: string
  json?: unknown
  body?: BodyInit
  headers?: Record<string, string>
  signal?: AbortSignal
}

export async function api<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json', ...(opts.headers ?? {}) }
  if (token) headers.Authorization = `Bearer ${token}`
  let body = opts.body
  if (opts.json !== undefined) {
    headers['Content-Type'] = 'application/json'
    body = JSON.stringify(opts.json)
  }
  let res: Response
  try {
    res = await fetch(path, { method: opts.method ?? (body ? 'POST' : 'GET'), headers, body, signal: opts.signal })
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e
    throw new ApiError(0, 'Network error — FileGrid is unreachable')
  }
  const traceId = res.headers.get('X-Trace-Id') ?? undefined
  if (res.status === 401 && token && !path.endsWith('/auth/login')) {
    setToken(null)
    window.dispatchEvent(new Event('filegrid:logout'))
  }
  if (!res.ok) {
    let problem: { detail?: string; code?: string; details?: Record<string, unknown>; traceId?: string } = {}
    try {
      problem = await res.json()
    } catch {
      /* not JSON */
    }
    throw new ApiError(res.status, problem.detail ?? `HTTP ${res.status}`, problem.code, problem.details, problem.traceId ?? traceId)
  }
  if (res.status === 204) return undefined as T
  const text = await res.text()
  return (text ? JSON.parse(text) : undefined) as T
}

export function errorMessage(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message} (${e.code})` : e.message
  if (e instanceof Error) return e.message
  return String(e)
}
