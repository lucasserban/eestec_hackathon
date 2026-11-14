import { useEffect, useState, type ButtonHTMLAttributes, type ReactNode } from 'react'
import { Icon, type IconName } from './icons'
import type { Category, Storage } from '../types'
import { CATEGORY_LABEL } from '../types'

export function cx(...c: (string | false | null | undefined)[]) {
  return c.filter(Boolean).join(' ')
}

export function InfoTip({ children }: { children: ReactNode }) {
  return (
    <span className="group relative inline-flex" tabIndex={0} aria-label={typeof children === 'string' ? children : undefined}>
      <Icon name="info" size={15} className="text-ink-3 group-hover:text-ink group-focus:text-ink" />
      <span role="tooltip" className="pointer-events-none absolute left-full top-1/2 z-20 ml-2 hidden w-64 -translate-y-1/2 rounded-md border border-line bg-card px-2.5 py-1.5 text-xs font-normal text-ink-2 shadow-lg group-hover:block group-focus:block">{children}</span>
    </span>
  )
}

export function Card({ title, subtitle, info, actions, children, className, bodyClassName, pad = true }: {
  title?: ReactNode; subtitle?: ReactNode; info?: ReactNode; actions?: ReactNode; children: ReactNode; className?: string; bodyClassName?: string; pad?: boolean
}) {
  return (
    <section className={cx('min-w-0 rounded-2xl border border-line bg-card shadow-sm', className)}>
      {(title || actions) && (
        <header className="flex flex-wrap items-start justify-between gap-3 border-b border-line px-4 py-3.5 md:px-6 md:py-4">
          <div className="min-w-0">
            {title && (
              <div className="flex items-center gap-1.5">
                <h2 className="text-base font-semibold text-ink">{title}</h2>
                {info && <InfoTip>{info}</InfoTip>}
              </div>
            )}
            {subtitle && <p className="mt-0.5 text-xs text-ink-3">{subtitle}</p>}
          </div>
          {actions && <div className="ml-auto flex grow flex-wrap items-center justify-end gap-2">{actions}</div>}
        </header>
      )}
      <div className={cx(pad ? 'p-4 md:p-6' : '', bodyClassName)}>{children}</div>
    </section>
  )
}

type BtnVariant = 'primary' | 'secondary' | 'ghost' | 'danger'

export function Button({ variant = 'secondary', icon, busy, children, className, ...rest }: {
  variant?: BtnVariant; icon?: IconName; busy?: boolean
} & ButtonHTMLAttributes<HTMLButtonElement>) {
  const styles: Record<BtnVariant, string> = {
    primary: 'bg-accent text-accent-ink hover:bg-accent-strong border-transparent font-semibold',
    secondary: 'bg-card-2 text-ink border-edge hover:bg-raise',
    ghost: 'bg-transparent text-ink-2 border-transparent hover:bg-card-2 hover:text-ink',
    danger: 'bg-crit/15 text-[#ff9b9b] border-crit/50 hover:bg-crit/25',
  }
  return (
    <button
      type="button"
      className={cx('inline-flex h-8 items-center justify-center gap-1.5 whitespace-nowrap rounded-md border px-3 text-xs transition-colors disabled:cursor-not-allowed disabled:opacity-50', styles[variant], className)}
      disabled={busy || rest.disabled}
      {...rest}
    >
      {busy ? <Spinner /> : icon ? <Icon name={icon} size={14} /> : null}
      {children}
    </button>
  )
}

export function Spinner({ size = 14 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" className="animate-spin" aria-hidden="true">
      <circle cx="12" cy="12" r="9" fill="none" stroke="currentColor" strokeOpacity="0.25" strokeWidth="3" />
      <path d="M21 12a9 9 0 0 0-9-9" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" />
    </svg>
  )
}

export function Badge({ children, tone = 'neutral', icon, title }: {
  children: ReactNode; tone?: 'neutral' | 'good' | 'warn' | 'serious' | 'crit' | 'accent'; icon?: IconName; title?: string
}) {
  const tones = {
    neutral: 'border-edge bg-card-2 text-ink-2',
    good: 'border-good/50 bg-good/12 text-[#7fe07f]',
    warn: 'border-warn/50 bg-warn/12 text-warn',
    serious: 'border-serious/50 bg-serious/12 text-serious',
    crit: 'border-crit/60 bg-crit/15 text-[#ff8f8f]',
    accent: 'border-accent/50 bg-accent/12 text-accent-strong',
  }
  return (
    <span title={title} className={cx('inline-flex items-center gap-1 whitespace-nowrap rounded-full border px-2 py-0.5 text-[11px] font-medium', tones[tone])}>
      {icon && <Icon name={icon} size={12} />}
      {children}
    </span>
  )
}

export const STORAGE_ICON: Record<Storage, IconName> = { S3: 'cloud', FTP: 'server', DB: 'database' }
export const STORAGE_COLOR: Record<Storage, string> = { S3: 'var(--series-7)', FTP: 'var(--series-5)', DB: 'var(--series-6)' }
export const CATEGORY_COLOR: Record<Category, string> = {
  METER_READINGS: 'var(--series-1)', FAULT_RECORDS: 'var(--series-2)', CONNECTION_DOCS: 'var(--series-3)', DRONE_VIDEOS: 'var(--series-4)',
}

export function StorageTag({ storage }: { storage: Storage }) {
  return (
    <span className="inline-flex items-center gap-1.5 text-xs text-ink">
      <span className="h-2 w-2 rounded-sm" style={{ background: STORAGE_COLOR[storage] }} />
      {storage}
    </span>
  )
}

export function CategoryTag({ category }: { category: Category }) {
  return (
    <span className="inline-flex items-center gap-1.5 text-xs text-ink-2">
      <span className="h-2 w-2 rounded-sm" style={{ background: CATEGORY_COLOR[category] }} />
      {CATEGORY_LABEL[category]}
    </span>
  )
}

export function HealthPill({ status, label }: { status: 'UP' | 'DOWN' | 'STARTING'; label: string }) {
  const tone = status === 'UP' ? 'good' : status === 'DOWN' ? 'crit' : 'warn'
  const icon: IconName = status === 'UP' ? 'checkCircle' : status === 'DOWN' ? 'xCircle' : 'refresh'
  return <Badge tone={tone} icon={icon}>{label} {status}</Badge>
}

export function Stat({ label, value, hint, tone }: { label: string; value: ReactNode; hint?: ReactNode; tone?: 'good' | 'crit' | 'warn' }) {
  return (
    <div className="rounded-lg border border-line bg-card-2 px-3 py-2.5">
      <div className="text-[11px] uppercase tracking-wide text-ink-3">{label}</div>
      <div className={cx('mt-1 text-xl font-semibold', tone === 'crit' ? 'text-[#ff8f8f]' : tone === 'warn' ? 'text-warn' : tone === 'good' ? 'text-[#7fe07f]' : 'text-ink')}>{value}</div>
      {hint && <div className="mt-0.5 text-[11px] text-ink-3">{hint}</div>}
    </div>
  )
}

export function Segmented<T extends string>({ value, options, onChange, size = 'md' }: {
  value: T; options: { value: T; label: ReactNode; title?: string }[]; onChange: (v: T) => void; size?: 'sm' | 'md'
}) {
  return (
    <div role="radiogroup" className="inline-flex w-fit rounded-md border border-edge bg-card-2 p-0.5">
      {options.map((o) => (
        <button
          key={o.value}
          type="button"
          role="radio"
          aria-checked={value === o.value}
          title={o.title}
          onClick={() => onChange(o.value)}
          className={cx('rounded px-2.5 text-xs transition-colors', size === 'sm' ? 'h-6' : 'h-7',
            value === o.value ? 'bg-accent text-accent-ink font-semibold' : 'text-ink-2 hover:text-ink')}
        >
          {o.label}
        </button>
      ))}
    </div>
  )
}

export function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: ReactNode }) {
  return (
    <label className="flex min-w-0 flex-col gap-1">
      <span className="text-[11px] uppercase tracking-wide text-ink-3">{label}</span>
      {children}
      {hint && <span className="text-[11px] text-ink-3">{hint}</span>}
    </label>
  )
}

export const inputClass = 'h-8 w-full min-w-0 rounded-md border border-edge bg-page px-2.5 text-xs text-ink placeholder:text-ink-3 focus:border-accent focus:outline-none'

export function Toggle({ checked, onChange, label, info, disabled, title }: {
  checked: boolean; onChange: (v: boolean) => void; label: ReactNode; info?: ReactNode; disabled?: boolean; title?: string
}) {
  return (
    <label className={cx('inline-flex items-center gap-2 text-xs', disabled ? 'cursor-not-allowed opacity-60' : 'cursor-pointer')} title={title}>
      <button
        type="button"
        role="switch"
        aria-checked={checked}
        disabled={disabled}
        onClick={() => onChange(!checked)}
        className={cx('relative h-5 w-9 shrink-0 rounded-full border transition-colors', checked ? 'border-accent bg-accent/80' : 'border-edge bg-card-2')}
      >
        <span className={cx('absolute top-0.5 h-3.5 w-3.5 rounded-full bg-ink transition-all', checked ? 'left-[18px]' : 'left-0.5')} />
      </button>
      <span className="text-ink-2">{label}</span>
      {info && <InfoTip>{info}</InfoTip>}
    </label>
  )
}

export function ProgressBar({ ratio, tone = 'accent', active }: { ratio: number; tone?: 'accent' | 'good' | 'crit' | 'warn'; active?: boolean }) {
  const colors = { accent: 'bg-accent', good: 'bg-good', crit: 'bg-crit', warn: 'bg-warn' }
  return (
    <div className="h-2 w-full overflow-hidden rounded-full bg-page" role="progressbar" aria-valuenow={Math.round(ratio * 100)} aria-valuemin={0} aria-valuemax={100}>
      <div className={cx('h-full rounded-full transition-[width] duration-300', colors[tone], active && 'progress-active')} style={{ width: `${Math.max(0, Math.min(1, ratio)) * 100}%` }} />
    </div>
  )
}

export function Hash({ value, label }: { value?: string | null; label?: string }) {
  const [copied, setCopied] = useState(false)
  if (!value) return <span className="text-ink-3">—</span>
  return (
    <button
      type="button"
      title={`${label ? label + ': ' : ''}${value} (click to copy)`}
      onClick={() => {
        void navigator.clipboard?.writeText(value).then(() => {
          setCopied(true)
          setTimeout(() => setCopied(false), 1200)
        })
      }}
      className="max-w-full break-all text-left font-mono text-[11px] text-ink-2 hover:text-ink"
    >
      {value}
      {copied && <span className="ml-2 text-accent">copied</span>}
    </button>
  )
}

export function ErrorNote({ children }: { children: ReactNode }) {
  if (!children) return null
  return (
    <div className="flex items-start gap-2 rounded-md border border-crit/50 bg-crit/10 px-3 py-2 text-xs text-[#ffb3b3]">
      <Icon name="alert" size={14} className="mt-0.5 shrink-0" />
      <div className="min-w-0 break-words">{children}</div>
    </div>
  )
}

export function Empty({ children }: { children: ReactNode }) {
  return <div className="rounded-lg border border-dashed border-edge px-4 py-8 text-center text-xs text-ink-3">{children}</div>
}

export function Modal({ open, onClose, title, children, wide }: { open: boolean; onClose: () => void; title: ReactNode; children: ReactNode; wide?: boolean }) {
  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && onClose()
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])
  if (!open) return null
  return (
    <div className="fixed inset-0 z-50 flex items-start justify-center overflow-y-auto bg-black/60 p-4 sm:p-8" onMouseDown={onClose}>
      <div
        role="dialog"
        aria-modal="true"
        className={cx('w-full rounded-xl border border-edge bg-card shadow-2xl', wide ? 'max-w-5xl' : 'max-w-2xl')}
        onMouseDown={(e) => e.stopPropagation()}
      >
        <header className="flex items-center justify-between gap-3 border-b border-line px-4 py-3">
          <h2 className="min-w-0 truncate text-sm font-semibold">{title}</h2>
          <Button variant="ghost" icon="x" onClick={onClose} aria-label="Close" />
        </header>
        <div className="p-4">{children}</div>
      </div>
    </div>
  )
}

export function KV({ rows }: { rows: [ReactNode, ReactNode][] }) {
  return (
    <dl className="grid grid-cols-[minmax(110px,max-content)_1fr] gap-x-4 gap-y-1.5 text-xs">
      {rows.map(([k, v], i) => (
        <div key={i} className="contents">
          <dt className="text-ink-3">{k}</dt>
          <dd className="min-w-0 break-words text-ink">{v}</dd>
        </div>
      ))}
    </dl>
  )
}

export function Th({ children, right }: { children?: ReactNode; right?: boolean }) {
  return <th className={cx('whitespace-nowrap border-b border-line px-3 py-2.5 md:px-4 md:py-3 text-[11px] font-medium uppercase tracking-wide text-ink-3', right ? 'text-right' : 'text-left')}>{children}</th>
}

export function Td({ children, right, mono, className }: { children?: ReactNode; right?: boolean; mono?: boolean; className?: string }) {
  return <td className={cx('border-b border-line/70 px-3 py-2.5 md:px-4 md:py-3 align-middle text-xs', right && 'num text-right', mono && 'font-mono', className)}>{children}</td>
}
