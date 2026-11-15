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
      <span role="tooltip" className="pointer-events-none absolute left-full top-1/2 z-20 ml-2 hidden w-64 -translate-y-1/2 rounded-xl border border-white/10 bg-raise px-3 py-2 text-xs font-normal leading-relaxed text-ink-2 shadow-xl group-hover:block group-focus:block">{children}</span>
    </span>
  )
}

/**
 * The page header every screen starts with: one clear title, one plain sentence
 * that says what the screen is for, and the main actions on the right.
 */
export function PageHeader({ title, subtitle, actions, badge }: { title: ReactNode; subtitle?: ReactNode; actions?: ReactNode; badge?: ReactNode }) {
  return (
    <div className="fg-rise flex flex-wrap items-end justify-between gap-x-6 gap-y-3">
      <div className="min-w-0">
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="text-2xl font-semibold tracking-tight text-ink md:text-[1.7rem]">{title}</h1>
          {badge}
        </div>
        {subtitle && <p className="mt-1.5 max-w-2xl text-sm leading-relaxed text-ink-3">{subtitle}</p>}
      </div>
      {actions && <div className="flex flex-wrap items-center gap-2">{actions}</div>}
    </div>
  )
}

/**
 * A section of a page. Flat by default (a heading and open space, no box), so
 * screens read like a document and not like a wall of cards. Use
 * variant="panel" only where a group really needs to look like one object.
 */
export function Card({ title, subtitle, info, actions, children, className, bodyClassName, pad = true, variant = 'flat' }: {
  title?: ReactNode; subtitle?: ReactNode; info?: ReactNode; actions?: ReactNode; children: ReactNode; className?: string; bodyClassName?: string; pad?: boolean
  variant?: 'flat' | 'panel'
}) {
  const panel = variant === 'panel'
  return (
    <section className={cx('min-w-0', panel && 'rounded-2xl border border-white/[0.07] bg-card/80 backdrop-blur-sm', className)}>
      {(title || actions) && (
        <header className={cx('flex flex-wrap items-end justify-between gap-3', panel ? 'px-5 pb-1 pt-5' : 'mb-4')}>
          <div className="min-w-0">
            {title && (
              <div className="flex items-center gap-1.5">
                <h2 className="text-lg font-semibold tracking-tight text-ink">{title}</h2>
                {info && <InfoTip>{info}</InfoTip>}
              </div>
            )}
            {subtitle && <p className="mt-0.5 text-sm text-ink-3">{subtitle}</p>}
          </div>
          {actions && <div className="ml-auto flex grow flex-wrap items-center justify-end gap-2">{actions}</div>}
        </header>
      )}
      <div className={cx(pad ? (panel ? 'p-5' : '') : '', bodyClassName)}>{children}</div>
    </section>
  )
}

type BtnVariant = 'primary' | 'secondary' | 'ghost' | 'danger'
type BtnSize = 'sm' | 'md' | 'lg' | 'xl'

export function Button({ variant = 'secondary', size = 'md', icon, busy, children, className, ...rest }: {
  variant?: BtnVariant; size?: BtnSize; icon?: IconName; busy?: boolean
} & ButtonHTMLAttributes<HTMLButtonElement>) {
  const styles: Record<BtnVariant, string> = {
    primary: 'bg-accent text-accent-ink hover:bg-accent-strong border-transparent font-semibold shadow-[0_0_0_1px_rgba(255,255,255,0.08)_inset,0_6px_20px_-8px_rgba(34,184,207,0.7)]',
    secondary: 'bg-white/[0.06] text-ink border-white/10 hover:bg-white/[0.11]',
    ghost: 'bg-transparent text-ink-2 border-transparent hover:bg-white/[0.07] hover:text-ink',
    danger: 'bg-crit/15 text-[#ff9b9b] border-crit/40 hover:bg-crit/25',
  }
  // sizes set height, padding, text and radius. A caller that passes its own h-* keeps full control of the height.
  const sizes: Record<BtnSize, string> = {
    sm: 'px-2.5 text-xs rounded-lg',
    md: 'px-3.5 text-[13px] rounded-xl',
    lg: 'px-5 text-base rounded-2xl gap-2.5',
    xl: 'px-6 text-lg rounded-2xl gap-3 font-semibold',
  }
  const heights: Record<BtnSize, string> = { sm: 'h-8', md: 'h-9', lg: 'h-12', xl: 'h-14' }
  const ownHeight = /(^|\s)h-/.test(className ?? '')
  return (
    <button
      type="button"
      className={cx('inline-flex items-center justify-center gap-1.5 whitespace-nowrap border transition-all active:scale-[0.985] disabled:cursor-not-allowed disabled:opacity-50',
        !ownHeight && heights[size], sizes[size], styles[variant], className)}
      disabled={busy || rest.disabled}
      {...rest}
    >
      {busy ? <Spinner size={size === 'xl' || size === 'lg' ? 18 : 14} /> : icon ? <Icon name={icon} size={size === 'xl' ? 22 : size === 'lg' ? 20 : 15} /> : null}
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
    neutral: 'bg-white/[0.07] text-ink-2',
    good: 'bg-good/15 text-[#6fe0a3]',
    warn: 'bg-warn/15 text-warn',
    serious: 'bg-serious/15 text-serious',
    crit: 'bg-crit/15 text-[#ff8f8f]',
    accent: 'bg-accent/15 text-accent-strong',
  }
  return (
    <span title={title} className={cx('inline-flex items-center gap-1 whitespace-nowrap rounded-full px-2.5 py-0.5 text-[11px] font-medium', tones[tone])}>
      {icon && <Icon name={icon} size={12} />}
      {children}
    </span>
  )
}

/** A small coloured dot + word: the quiet way to show a state. */
export function StatusDot({ tone, children }: { tone: 'good' | 'warn' | 'crit' | 'accent' | 'neutral'; children?: ReactNode }) {
  const dot = { good: 'bg-good', warn: 'bg-warn', crit: 'bg-crit', accent: 'bg-accent', neutral: 'bg-ink-3' }[tone]
  return (
    <span className="inline-flex items-center gap-2 text-xs text-ink-2">
      <span className={cx('h-2 w-2 rounded-full', dot, tone === 'crit' && 'animate-pulse')} />
      {children}
    </span>
  )
}

/** Initials in a circle, so people are recognisable at a glance. */
export function Avatar({ name, size = 28 }: { name: string; size?: number }) {
  const initials = name.replace(/[^A-Za-z0-9 _.-]/g, '').split(/[ _.-]+/).filter(Boolean).slice(0, 2).map((p) => p[0]?.toUpperCase()).join('') || '?'
  let h = 0
  for (const ch of name) h = (h * 31 + ch.charCodeAt(0)) % 360
  return (
    <span title={name} className="inline-flex shrink-0 items-center justify-center rounded-full font-semibold text-white/90"
          style={{ width: size, height: size, fontSize: size * 0.4, background: `hsl(${h} 45% 34%)` }}>{initials}</span>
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

/** A figure: a big number with a quiet label. No box. */
export function Stat({ label, value, hint, tone }: { label: string; value: ReactNode; hint?: ReactNode; tone?: 'good' | 'crit' | 'warn' }) {
  return (
    <div className="min-w-0">
      <div className="text-xs text-ink-3">{label}</div>
      <div className={cx('num mt-1 text-3xl font-semibold tracking-tight', tone === 'crit' ? 'text-[#ff8f8f]' : tone === 'warn' ? 'text-warn' : tone === 'good' ? 'text-[#6fe0a3]' : 'text-ink')}>{value}</div>
      {hint && <div className="mt-1 text-xs text-ink-3">{hint}</div>}
    </div>
  )
}

export function Segmented<T extends string>({ value, options, onChange, size = 'md' }: {
  value: T; options: { value: T; label: ReactNode; title?: string }[]; onChange: (v: T) => void; size?: 'sm' | 'md'
}) {
  return (
    <div role="radiogroup" className="inline-flex w-fit max-w-full flex-wrap rounded-xl bg-white/[0.05] p-1">
      {options.map((o) => (
        <button
          key={o.value}
          type="button"
          role="radio"
          aria-checked={value === o.value}
          title={o.title}
          onClick={() => onChange(o.value)}
          className={cx('rounded-lg px-3 text-[13px] transition-colors', size === 'sm' ? 'h-7 text-xs' : 'h-8',
            value === o.value ? 'bg-white/[0.13] font-semibold text-ink shadow-sm' : 'text-ink-3 hover:text-ink')}
        >
          {o.label}
        </button>
      ))}
    </div>
  )
}

export function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: ReactNode }) {
  return (
    <label className="flex min-w-0 flex-col gap-1.5">
      <span className="text-xs font-medium text-ink-2">{label}</span>
      {children}
      {hint && <span className="text-xs text-ink-3">{hint}</span>}
    </label>
  )
}

export const inputClass = 'h-10 w-full min-w-0 rounded-xl border border-white/10 bg-white/[0.04] px-3 text-sm text-ink placeholder:text-ink-3 transition-colors focus:border-accent/70 focus:bg-white/[0.06] focus:outline-none'

export function Toggle({ checked, onChange, label, info, disabled, title }: {
  checked: boolean; onChange: (v: boolean) => void; label: ReactNode; info?: ReactNode; disabled?: boolean; title?: string
}) {
  return (
    <label className={cx('inline-flex items-center gap-2.5 text-sm', disabled ? 'cursor-not-allowed opacity-60' : 'cursor-pointer')} title={title}>
      <button
        type="button"
        role="switch"
        aria-checked={checked}
        disabled={disabled}
        onClick={() => onChange(!checked)}
        className={cx('relative h-6 w-11 shrink-0 rounded-full transition-colors', checked ? 'bg-accent' : 'bg-white/15')}
      >
        <span className={cx('absolute top-1 h-4 w-4 rounded-full bg-white shadow transition-all', checked ? 'left-6' : 'left-1')} />
      </button>
      <span className="text-ink-2">{label}</span>
      {info && <InfoTip>{info}</InfoTip>}
    </label>
  )
}

export function ProgressBar({ ratio, tone = 'accent', active }: { ratio: number; tone?: 'accent' | 'good' | 'crit' | 'warn'; active?: boolean }) {
  const colors = { accent: 'bg-accent', good: 'bg-good', crit: 'bg-crit', warn: 'bg-warn' }
  return (
    <div className="h-2 w-full overflow-hidden rounded-full bg-white/[0.08]" role="progressbar" aria-valuenow={Math.round(ratio * 100)} aria-valuemin={0} aria-valuemax={100}>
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
    <div className="flex items-start gap-2.5 rounded-xl bg-crit/12 px-3.5 py-2.5 text-sm text-[#ffb3b3]">
      <Icon name="alert" size={16} className="mt-0.5 shrink-0" />
      <div className="min-w-0 break-words">{children}</div>
    </div>
  )
}

/** A friendly empty state: an icon and a sentence, not a dashed rectangle. */
export function Empty({ children, icon = 'inbox' }: { children: ReactNode; icon?: IconName }) {
  return (
    <div className="flex flex-col items-center gap-3 px-4 py-12 text-center text-sm text-ink-3">
      <span className="flex h-12 w-12 items-center justify-center rounded-2xl bg-white/[0.05] text-ink-3"><Icon name={icon} size={22} /></span>
      <div className="max-w-sm leading-relaxed">{children}</div>
    </div>
  )
}

function useEscape(open: boolean, onClose: () => void) {
  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && onClose()
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])
}

export function Modal({ open, onClose, title, children, wide }: { open: boolean; onClose: () => void; title: ReactNode; children: ReactNode; wide?: boolean }) {
  useEscape(open, onClose)
  if (!open) return null
  return (
    <div className="fixed inset-0 z-50 flex items-start justify-center overflow-y-auto bg-black/70 p-4 backdrop-blur-sm sm:p-8" onMouseDown={onClose}>
      <div
        role="dialog"
        aria-modal="true"
        className={cx('fg-rise w-full rounded-3xl border border-white/10 bg-[#0e1217] shadow-2xl', wide ? 'max-w-5xl' : 'max-w-2xl')}
        onMouseDown={(e) => e.stopPropagation()}
      >
        <header className="flex items-center justify-between gap-3 px-6 pb-2 pt-5">
          <h2 className="min-w-0 truncate text-lg font-semibold tracking-tight">{title}</h2>
          <Button variant="ghost" icon="x" onClick={onClose} aria-label="Close" />
        </header>
        <div className="px-6 pb-6 pt-2">{children}</div>
      </div>
    </div>
  )
}

/**
 * Details that belong to something in a list (a file, an incident) open in a
 * panel that slides in from the right, so the list stays visible behind it.
 * On phones it becomes a full-height sheet.
 */
export function Drawer({ open, onClose, title, subtitle, children, width = 'max-w-xl' }: {
  open: boolean; onClose: () => void; title: ReactNode; subtitle?: ReactNode; children: ReactNode; width?: string
}) {
  useEscape(open, onClose)
  if (!open) return null
  return (
    <div className="fixed inset-0 z-50 flex justify-end bg-black/60 backdrop-blur-[2px]" onMouseDown={onClose}>
      <aside
        role="dialog"
        aria-modal="true"
        className={cx('fg-slide-in flex h-full w-full flex-col border-l border-white/10 bg-[#0c1015] shadow-2xl max-md:fg-sheet-in', width)}
        onMouseDown={(e) => e.stopPropagation()}
      >
        <header className="flex items-start justify-between gap-3 border-b border-white/[0.07] px-6 py-5">
          <div className="min-w-0">
            <h2 className="break-words text-lg font-semibold leading-snug tracking-tight">{title}</h2>
            {subtitle && <div className="mt-1 text-sm text-ink-3">{subtitle}</div>}
          </div>
          <Button variant="ghost" icon="x" onClick={onClose} aria-label="Close" />
        </header>
        <div className="min-h-0 flex-1 overflow-y-auto px-6 py-5">{children}</div>
      </aside>
    </div>
  )
}

export function KV({ rows }: { rows: [ReactNode, ReactNode][] }) {
  return (
    <dl className="grid grid-cols-[minmax(110px,max-content)_1fr] gap-x-5 gap-y-2.5 text-sm">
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
  return <th className={cx('whitespace-nowrap border-b border-white/[0.07] px-3 py-3 text-xs font-medium text-ink-3 md:px-4', right ? 'text-right' : 'text-left')}>{children}</th>
}

export function Td({ children, right, mono, className }: { children?: ReactNode; right?: boolean; mono?: boolean; className?: string }) {
  return <td className={cx('border-b border-white/[0.05] px-3 py-3.5 align-middle text-sm md:px-4', right && 'num text-right', mono && 'font-mono', className)}>{children}</td>
}
