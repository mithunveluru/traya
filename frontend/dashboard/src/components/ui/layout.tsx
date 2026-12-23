import type { ReactNode } from "react";
import { NavLink } from "react-router-dom";

/* ── Page furniture ─────────────────────────────────────────
   Consistent page rhythm: title block, then sections on an 8pt scale. */

export function PageHeader({
  eyebrow,
  title,
  description,
  actions,
}: {
  eyebrow?: ReactNode;
  title: ReactNode;
  description?: ReactNode;
  actions?: ReactNode;
}) {
  return (
    <header className="mb-8 flex flex-wrap items-start justify-between gap-4">
      <div className="min-w-0">
        {eyebrow && <div className="mb-1.5 text-[13px] text-ink-3">{eyebrow}</div>}
        <h1 className="text-[22px] font-semibold leading-tight tracking-[-0.01em] text-ink">
          {title}
        </h1>
        {description && (
          <p className="mt-1.5 max-w-2xl text-sm leading-relaxed text-ink-2">{description}</p>
        )}
      </div>
      {actions && <div className="flex shrink-0 items-center gap-2">{actions}</div>}
    </header>
  );
}

export function Section({
  title,
  hint,
  actions,
  children,
}: {
  title: ReactNode;
  hint?: ReactNode;
  actions?: ReactNode;
  children: ReactNode;
}) {
  return (
    <section className="mb-8">
      <div className="mb-3 flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-baseline gap-2.5">
          <h2 className="text-[15px] font-semibold tracking-[-0.005em] text-ink">{title}</h2>
          {hint && <span className="text-[13px] text-ink-3">{hint}</span>}
        </div>
        {actions}
      </div>
      {children}
    </section>
  );
}

/* ── Tabs (route-driven, so every view stays deep-linkable) ── */

export function RouteTabs({ tabs }: { tabs: { to: string; label: string; end?: boolean }[] }) {
  return (
    <div className="mb-6 flex gap-1 overflow-x-auto border-b border-hairline">
      {tabs.map((tab) => (
        <NavLink
          key={tab.to}
          to={tab.to}
          end={tab.end}
          className={({ isActive }) =>
            `-mb-px border-b-2 px-3 pb-2.5 pt-2 text-[13px] transition-colors ${
              isActive
                ? "border-brand font-medium text-ink"
                : "border-transparent text-ink-2 hover:border-hairline-strong hover:text-ink"
            }`
          }
        >
          {tab.label}
        </NavLink>
      ))}
    </div>
  );
}

/* Dialog moved to ./dialog as a Radix primitive — focus trap, scroll lock and
   aria wiring are not worth re-deriving by hand. */
