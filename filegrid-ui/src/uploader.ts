// Resumable chunked uploads that survive slow / lossy field connections.
//
//  * init → PATCH chunk N (5 MB, X-Chunk-Sha256) → complete
//  * failed chunks are retried automatically with exponential backoff, forever,
//    until the user pauses — no manual intervention on a flaky link
//  * the upload id is remembered per file fingerprint (localStorage), so after a
//    page reload re-selecting the same file resumes from the server's
//    acknowledged chunks instead of starting over
//  * browser memory stays bounded: only the chunks in flight are read

import { api, ApiError, errorMessage, getToken } from './api'
import type { Category, FileView, UploadSession } from './types'

export type UploadState =
  | 'starting' | 'uploading' | 'paused' | 'offline' | 'retrying' | 'assembling' | 'completed' | 'failed'

export interface UploadMeta {
  category: Category
  region?: string
  severity?: string
  description?: string
  reference?: string
}

export interface UploadItem {
  key: string
  file: File
  meta: UploadMeta
  uploadId?: string
  chunkSize: number
  totalChunks: number
  done: Set<number>
  inflightLoaded: Map<number, number>
  state: UploadState
  message?: string
  error?: string
  fileView?: FileView
  retries: number
  resumedChunks: number
  startedAt: number
  bytesPerSecond: number
  traceId?: string
}

const CONCURRENCY = 3
const MAX_BACKOFF_MS = 8000

function fingerprint(file: File, category: Category) {
  return `filegrid.upload:${category}:${file.name}:${file.size}:${file.lastModified}`
}

function lsGet(k: string) {
  try {
    return localStorage.getItem(k)
  } catch {
    return null
  }
}

function lsSet(k: string, v: string | null) {
  try {
    if (v === null) localStorage.removeItem(k)
    else localStorage.setItem(k, v)
  } catch {
    /* ignore */
  }
}

async function sha256Hex(buf: ArrayBuffer): Promise<string | undefined> {
  if (!globalThis.crypto?.subtle) return undefined // only in secure contexts (HTTPS / localhost)
  const d = await crypto.subtle.digest('SHA-256', buf)
  return Array.from(new Uint8Array(d), (b) => b.toString(16).padStart(2, '0')).join('')
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms))

export class UploadManager {
  items: UploadItem[] = []
  flaky = false
  private version = 0
  private listeners = new Set<() => void>()
  private xhrs = new Map<string, Set<XMLHttpRequest>>()
  private generation = new Map<string, number>()

  subscribe = (fn: () => void) => {
    this.listeners.add(fn)
    return () => this.listeners.delete(fn)
  }

  getVersion = () => this.version

  private emit() {
    this.version++
    this.listeners.forEach((l) => l())
  }

  add(file: File, meta: UploadMeta) {
    const item: UploadItem = {
      key: `${Date.now()}-${Math.random().toString(36).slice(2)}`,
      file,
      meta,
      chunkSize: 0,
      totalChunks: 0,
      done: new Set(),
      inflightLoaded: new Map(),
      state: 'starting',
      retries: 0,
      resumedChunks: 0,
      startedAt: Date.now(),
      bytesPerSecond: 0,
    }
    this.items = [item, ...this.items]
    this.emit()
    void this.run(item)
    return item
  }

  remove(key: string) {
    this.abortInflight(key)
    this.items = this.items.filter((i) => i.key !== key)
    this.emit()
  }

  pause(key: string) {
    const it = this.find(key)
    if (!it || it.state === 'completed') return
    this.bump(key)
    this.abortInflight(key)
    it.state = 'paused'
    it.message = 'Paused — acknowledged chunks are kept on the server'
    this.emit()
  }

  resume(key: string) {
    const it = this.find(key)
    if (!it || it.state === 'completed' || it.state === 'assembling') return
    it.state = 'starting'
    it.error = undefined
    this.emit()
    void this.run(it)
  }

  /** Demo: kill the connection mid-transfer; the upload recovers on its own. */
  dropNetwork(key: string, offlineMs = 4000) {
    const it = this.find(key)
    if (!it || !['uploading', 'retrying', 'starting'].includes(it.state)) return
    const gen = this.bump(key)
    this.abortInflight(key)
    it.state = 'offline'
    it.message = `Connection lost — auto-resuming in ${Math.round(offlineMs / 1000)}s from the last acknowledged chunk`
    this.emit()
    setTimeout(() => {
      if (this.generation.get(key) === gen && it.state === 'offline') {
        it.state = 'starting'
        this.emit()
        void this.run(it)
      }
    }, offlineMs)
  }

  setFlaky(v: boolean) {
    this.flaky = v
    this.emit()
  }

  progress(it: UploadItem) {
    let bytes = 0
    it.done.forEach((i) => (bytes += this.chunkLen(it, i)))
    it.inflightLoaded.forEach((v) => (bytes += v))
    return { bytes: Math.min(bytes, it.file.size), ratio: it.file.size === 0 ? (it.done.size ? 1 : 0) : Math.min(1, bytes / it.file.size) }
  }

  private find(key: string) {
    return this.items.find((i) => i.key === key)
  }

  private bump(key: string) {
    const g = (this.generation.get(key) ?? 0) + 1
    this.generation.set(key, g)
    return g
  }

  private abortInflight(key: string) {
    this.xhrs.get(key)?.forEach((x) => x.abort())
    this.xhrs.get(key)?.clear()
    const it = this.find(key)
    it?.inflightLoaded.clear()
  }

  private chunkLen(it: UploadItem, i: number) {
    if (it.totalChunks === 0) return 0
    return i < it.totalChunks - 1 ? it.chunkSize : it.file.size - it.chunkSize * (it.totalChunks - 1)
  }

  private async run(it: UploadItem) {
    const gen = this.bump(it.key)
    const alive = () => this.generation.get(it.key) === gen
    try {
      await this.ensureSession(it)
      if (!alive()) return
      if (it.state === 'completed') {
        this.emit()
        return
      }
      it.state = 'uploading'
      it.message = it.resumedChunks > 0 ? `Resumed: server already had ${it.resumedChunks}/${it.totalChunks} chunks` : undefined
      this.emit()

      const started = performance.now()
      const startBytes = this.progress(it).bytes
      const meter = setInterval(() => {
        const secs = (performance.now() - started) / 1000
        it.bytesPerSecond = secs > 0 ? (this.progress(it).bytes - startBytes) / secs : 0
        this.emit()
      }, 500)

      try {
        const queue = Array.from({ length: it.totalChunks }, (_, i) => i).filter((i) => !it.done.has(i))
        const worker = async () => {
          while (alive() && queue.length > 0) {
            const idx = queue.shift()!
            await this.sendWithRetry(it, idx, alive)
          }
        }
        await Promise.all(Array.from({ length: Math.min(CONCURRENCY, Math.max(1, queue.length)) }, worker))
      } finally {
        clearInterval(meter)
      }
      if (!alive()) return
      if (it.done.size !== it.totalChunks) throw new Error('Not all chunks were acknowledged')
      await this.complete(it, alive)
    } catch (e) {
      if (!alive()) return
      it.state = 'failed'
      it.error = errorMessage(e)
      this.emit()
    }
  }

  private async ensureSession(it: UploadItem) {
    const fp = fingerprint(it.file, it.meta.category)
    if (!it.uploadId) {
      const remembered = lsGet(fp)
      if (remembered) {
        try {
          const s = await api<UploadSession>(`/api/v1/uploads/${remembered}`)
          if (s.status === 'UPLOADING' || s.status === 'FAILED') {
            it.uploadId = s.uploadId
            it.resumedChunks = s.receivedChunks.length
          } else if (s.status === 'COMPLETED' && s.fileId) {
            lsSet(fp, null)
          }
        } catch {
          lsSet(fp, null)
        }
      }
    }
    if (!it.uploadId) {
      const s = await api<UploadSession>('/api/v1/uploads/init', {
        json: {
          category: it.meta.category,
          fileName: it.file.name,
          contentType: it.file.type || 'application/octet-stream',
          totalSize: it.file.size,
          region: it.meta.region || undefined,
          severity: it.meta.severity || undefined,
          description: it.meta.description || undefined,
          reference: it.meta.reference || undefined,
        },
      })
      it.uploadId = s.uploadId
      lsSet(fp, s.uploadId)
    }
    // Always ask the server what it really has (source of truth after a drop).
    const s = await api<UploadSession>(`/api/v1/uploads/${it.uploadId}`)
    it.chunkSize = s.chunkSize
    it.totalChunks = s.totalChunks
    it.done = new Set(s.receivedChunks)
    it.traceId = s.traceId
    if (s.status === 'COMPLETED' && s.fileId) {
      it.fileView = await api<FileView>(`/api/v1/files/${s.fileId}`)
      it.state = 'completed'
    }
  }

  private async sendWithRetry(it: UploadItem, idx: number, alive: () => boolean) {
    let attempt = 0
    while (alive()) {
      try {
        await this.sendChunk(it, idx)
        it.done.add(idx)
        it.inflightLoaded.delete(idx)
        if (it.state === 'retrying') it.state = 'uploading'
        this.emit()
        return
      } catch (e) {
        it.inflightLoaded.delete(idx)
        if (!alive()) return
        if (e instanceof ApiError && e.status >= 400 && e.status < 500 && ![408, 409, 422, 429].includes(e.status) && e.code !== 'CHUNK_INCOMPLETE' && e.code !== 'CHUNK_INTERRUPTED') {
          throw e // permanent (e.g. upload aborted / expired)
        }
        attempt++
        it.retries++
        it.state = 'retrying'
        const wait = Math.min(MAX_BACKOFF_MS, 250 * 2 ** Math.min(attempt, 6)) * (0.7 + Math.random() * 0.6)
        it.message = `Chunk ${idx + 1} failed (${errorMessage(e)}) — retry #${attempt} in ${(wait / 1000).toFixed(1)}s`
        this.emit()
        await sleep(wait)
      }
    }
  }

  private async sendChunk(it: UploadItem, idx: number) {
    const start = idx * it.chunkSize
    const blob = it.file.slice(start, start + this.chunkLen(it, idx))
    const buf = await blob.arrayBuffer()
    const sha = await sha256Hex(buf)
    await new Promise<void>((resolve, reject) => {
      const xhr = new XMLHttpRequest()
      let set = this.xhrs.get(it.key)
      if (!set) {
        set = new Set()
        this.xhrs.set(it.key, set)
      }
      set.add(xhr)
      xhr.open('PATCH', `/api/v1/uploads/${it.uploadId}/chunk?index=${idx}`)
      xhr.setRequestHeader('Content-Type', 'application/octet-stream')
      const token = getToken()
      if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`)
      if (sha) xhr.setRequestHeader('X-Chunk-Sha256', sha)
      xhr.upload.onprogress = (ev) => {
        it.inflightLoaded.set(idx, ev.loaded)
      }
      const cleanup = () => set!.delete(xhr)
      xhr.onload = () => {
        cleanup()
        if (xhr.status >= 200 && xhr.status < 300) return resolve()
        let code: string | undefined
        let detail = `HTTP ${xhr.status}`
        try {
          const p = JSON.parse(xhr.responseText)
          code = p.code
          detail = p.detail ?? detail
        } catch {
          /* ignore */
        }
        reject(new ApiError(xhr.status, detail, code))
      }
      xhr.onerror = () => {
        cleanup()
        reject(new Error('network error'))
      }
      xhr.onabort = () => {
        cleanup()
        reject(new Error('connection dropped'))
      }
      xhr.ontimeout = () => {
        cleanup()
        reject(new Error('timeout'))
      }
      xhr.timeout = 120_000
      xhr.send(buf)
      if (this.flaky && Math.random() < 0.3) {
        // Simulated packet loss: kill this transfer part-way through.
        setTimeout(() => xhr.readyState !== XMLHttpRequest.DONE && xhr.abort(), 50 + Math.random() * 400)
      }
    })
  }

  private async complete(it: UploadItem, alive: () => boolean) {
    it.state = 'assembling'
    it.message = 'All chunks acknowledged — FileGrid is hashing, encrypting and storing the file'
    this.emit()
    let attempt = 0
    while (alive()) {
      try {
        const r = await api<{ status?: string; file?: FileView } & Partial<UploadSession>>(`/api/v1/uploads/${it.uploadId}/complete`, { method: 'POST' })
        if (r.file) return this.finish(it, r.file)
        break
      } catch (e) {
        if (e instanceof ApiError && e.status === 409 && e.code === 'CHUNKS_MISSING') throw e
        if (e instanceof ApiError && e.status >= 400 && e.status < 500 && e.status !== 429) throw e
        attempt++
        it.message = `Finalising failed (${errorMessage(e)}) — retrying`
        this.emit()
        await sleep(Math.min(MAX_BACKOFF_MS, 500 * 2 ** attempt))
      }
    }
    // Large files: poll until the background assembly finishes.
    while (alive()) {
      await sleep(1000)
      try {
        const s = await api<UploadSession>(`/api/v1/uploads/${it.uploadId}`)
        if (s.status === 'COMPLETED' && s.fileId) {
          return this.finish(it, await api<FileView>(`/api/v1/files/${s.fileId}`))
        }
        if (s.status === 'FAILED') throw new Error(s.error ?? 'assembly failed')
      } catch (e) {
        if (e instanceof ApiError && e.status !== 0 && e.status < 500) throw e
      }
    }
  }

  private finish(it: UploadItem, f: FileView) {
    it.fileView = f
    it.state = 'completed'
    it.message = f.failover ? `Stored on fallback ${f.storageBackend} (primary ${f.intendedStorage} unavailable)` : `Stored on ${f.storageBackend}`
    lsSet(fingerprint(it.file, it.meta.category), null)
    this.emit()
  }
}

export const uploads = new UploadManager()

/** Synthetic test files so the demo needs nothing on disk. */
export function syntheticFile(kind: 'drone' | 'fault' | 'doc', sizeMb: number): File {
  const mb = 1024 * 1024
  const block = new Uint8Array(mb)
  crypto.getRandomValues(block.subarray(0, 65536))
  for (let i = 65536; i < mb; i++) block[i] = block[i % 65536] ^ (i & 0xff)
  const parts: BlobPart[] = []
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  if (kind === 'doc') parts.push('%PDF-1.7\n% FileGrid synthetic connection request — contains (fake) personal data\n')
  if (kind === 'fault') parts.push(`ST-DOB-042,FileGrid-Sim,1999\n3,3A,0D\n${stamp}\nBINARY\n`)
  for (let i = 0; i < sizeMb; i++) {
    const header = new TextEncoder().encode(`#block ${i} ${stamp}\n`)
    parts.push(header, block)
  }
  const name = kind === 'drone' ? `drone_line_inspection_${stamp}.mp4` : kind === 'fault' ? `fault_ST-DOB-042_${stamp}.dat` : `cerere_racordare_${stamp}.pdf`
  const type = kind === 'drone' ? 'video/mp4' : kind === 'doc' ? 'application/pdf' : 'application/octet-stream'
  return new File(parts, name, { type, lastModified: Date.now() })
}
