export type Category = 'METER_READINGS' | 'FAULT_RECORDS' | 'CONNECTION_DOCS' | 'DRONE_VIDEOS'
export type Storage = 'S3' | 'FTP' | 'DB'
export type Severity = 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL'

export const CATEGORIES: Category[] = ['METER_READINGS', 'FAULT_RECORDS', 'CONNECTION_DOCS', 'DRONE_VIDEOS']
export const MANUAL_CATEGORIES: Category[] = ['FAULT_RECORDS', 'CONNECTION_DOCS', 'DRONE_VIDEOS']
export const STORAGES: Storage[] = ['S3', 'FTP', 'DB']
export const REGIONS = ['Muntenia', 'Banat', 'Dobrogea'] as const
export const SEVERITIES: Severity[] = ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL']

export const CATEGORY_LABEL: Record<Category, string> = {
  METER_READINGS: 'Meter readings',
  FAULT_RECORDS: 'Fault records',
  CONNECTION_DOCS: 'Connection docs',
  DRONE_VIDEOS: 'Drone videos',
}

export interface FileView {
  id: string
  category: Category
  originalName: string
  contentType?: string
  sizeBytes: number
  storedSizeBytes: number
  originalSha256: string
  storedSha256: string
  encrypted: boolean
  encryptionAlg?: string
  storageBackend: Storage
  storageKey: string
  intendedStorage: Storage
  failover: boolean
  status: 'AVAILABLE' | 'CORRUPTED'
  region?: string
  severity?: Severity
  attributes: Record<string, unknown>
  uploadedBy: string
  traceId?: string
  createdAt: string
  lastVerifiedAt?: string
  lastVerifyOk?: boolean
  integrityReport?: Record<string, unknown>
}

export interface Page<T> {
  items: T[]
  page: number
  size: number
  hasMore: boolean
  total?: number
  totalPages?: number
}

export interface Policy {
  category: Category
  primaryStorage: Storage
  fallbackStorage: Storage
  encryptionRequired: boolean
  maxRetries: number
  version: number
  updatedAt: string
  updatedBy: string
}

export interface StorageSnapshot {
  storage: Storage
  status: 'UP' | 'DOWN' | 'STARTING'
  latencyMs: number
  detail: string
  checkedAt?: string
  since?: string
  simulatedOutage: boolean
  simulatedLatencyMs: number
  circuit: string
}

export interface AlertTicket {
  status: 'OPEN' | 'ACKNOWLEDGED' | 'IN_PROGRESS' | 'RESOLVED'
  priority: 'P1' | 'P2' | 'P3' | 'P4'
  assignedUsers: string[]
  assignedGroups: string[]
  assessmentCategory: string
  actionRequired: string
  sla: string
  notes: string
  checklist: string[]
  assessedBy: string
  assessedAt: string
  resolvedBy?: string
  resolvedAt?: string
  acceptedBy?: Record<string, string>
}

export interface MyTask {
  alert: Alert
  via: string[]
}

export interface AssigneeUser {
  username: string
  role: 'FIELD' | 'DISPATCH' | 'ADMIN'
  region: string
  specialty: string
}

export interface AssigneeGroup {
  id: string
  name: string
  role: 'FIELD' | 'DISPATCH' | 'ADMIN'
  region: string
  description: string
  membersCount: number
}

export interface AssigneesResponse {
  users: AssigneeUser[]
  groups: AssigneeGroup[]
}

export interface Alert {
  id: number
  rule: string
  severity: 'INFO' | 'WARNING' | 'CRITICAL'
  title: string
  message: string
  details: Record<string, unknown> & { ticket?: AlertTicket }
  firstSeen: string
  lastSeen: string
  occurrences: number
  resolvedAt?: string
  acknowledgedBy?: string
  acknowledgedAt?: string
}

export interface BulkheadSnapshot {
  executor: string
  threads: number
  active: number
  queued: number
  queueCapacity: number
  completed: number
  rejected: number
}

export interface Overview {
  servedBy: string
  storages: StorageSnapshot[]
  bulkheads: Record<Category, BulkheadSnapshot>
  activeAlerts: Alert[]
  policies: Policy[]
  simulation: { meterMode: string; faultMode: string }
  headline: Record<string, number>
}

export interface SpanDto {
  step: string
  startedAt: string
  offsetMs: number
  durationMs: number
  status: 'OK' | 'WARN' | 'ERROR'
  attributes: Record<string, unknown>
  instance?: string
}

export interface TraceDto {
  traceId: string
  startedAt: string
  totalMs: number
  spans: SpanDto[]
}

export interface TraceSummary {
  traceId: string
  startedAt: string
  totalMs: number
  steps: number
  method?: string
  path?: string
  hasError: boolean
}

export interface UploadSession {
  uploadId: string
  category: Category
  fileName: string
  totalSize: number
  chunkSize: number
  totalChunks: number
  status: 'UPLOADING' | 'ASSEMBLING' | 'COMPLETED' | 'FAILED' | 'ABORTED' | 'EXPIRED'
  receivedChunks: number[]
  receivedBytes: number
  fileId?: string
  error?: string
  traceId?: string
}

export interface VerificationResult {
  fileId: string
  valid: boolean
  verdict: string
  storage: Storage
  storageKey: string
  expectedStoredBytes: number
  actualStoredBytes: number
  expectedStoredSha256: string
  actualStoredSha256?: string
  encrypted: boolean
  expectedOriginalSha256: string
  actualOriginalSha256?: string
  gcmAuthentication: string
  failedSegment?: number
  durationMs: number
  verifiedAt: string
}

export interface MetricsRow {
  category: string
  storage: string
  operation: string
  total: number
  errors: number
  duplicates: number
  p50?: number
  p95?: number
  p99?: number
  bytes: number
  errorRate: number
  filesPerSecond: number
  mbPerSecond: number
  transferMBps?: number
}

export interface TimeseriesRow {
  t: string
  series: string
  total: number
  errors: number
  p50?: number
  p95?: number
  p99?: number
  bytes: number
  perSecond: number
  mbPerSecond: number
}

export interface AuditEntry {
  id: number
  ts: string
  actor: string
  clientIp?: string
  action: string
  fileId?: string
  category?: string
  status: string
  traceId?: string
  details?: string
  entryHash: string
}
