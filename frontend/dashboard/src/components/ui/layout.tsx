import { useEffect, type ReactNode } from "react";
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
    <div className="mb-6 flex gap-1 border-b border-hairline">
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

/* ── Table primitives ────────────────────────────────────────
   Sticky header, hairline rows, comfortable-but-dense 44px rhythm. */

export function Table({ children, className = "" }: { children: ReactNode; className?: string }) {
  return (
    <div className={`overflow-x-auto ${className}`}>
      <table className="w-full border-collapse text-sm">{children}</table>
    </div>
  );
}

export function Th({
  children = null,
  sortable,
  active,
  direction,
  onClick,
  className = "",
}: {
  children?: ReactNode;
  sortable?: boolean;
  active?: boolean;
  direction?: "asc" | "desc";
  onClick?: () => void;
  className?: string;
}) {
  return (
    <th
      scope="col"
      className={`sticky top-0 z-10 border-b border-hairline bg-sunken/70 px-4 py-2.5 text-left text-[12px] font-medium text-ink-3 backdrop-blur ${className}`}
    >
      {sortable ? (
        <button
          onClick={onClick}
          className={`inline-flex items-center gap-1 transition-colors hover:text-ink ${
            active ? "text-ink" : ""
          }`}
        >
          {children}
          <span className={`text-[9px] ${active ? "opacity-100" : "opacity-0"}`}>
            {direction === "asc" ? "▲" : "▼"}
          </span>
        </button>
      ) : (
        children
      )}
    </th>
  );
}

export function Td({ children, className = "" }: { children: ReactNode; className?: string }) {
  return (
    <td className={`border-b border-hairline px-4 py-3 align-middle ${className}`}>{children}</td>
  );
}

export function Tr({
  children,
  onClick,
  className = "",
}: {
  children: ReactNode;
  onClick?: () => void;
  className?: string;
}) {
  return (
    <tr
      onClick={onClick}
      className={`group transition-colors last:[&>td]:border-0 ${
        onClick ? "cursor-pointer hover:bg-sunken/70" : ""
      } ${className}`}
    >
      {children}
    </tr>
  );
}

/* ── Dialog ─────────────────────────────────────────────────
   Used by the command palette; escape and backdrop both dismiss. */

export function Dialog({
  open,
  onClose,
  children,
  labelledBy,
}: {
  open: boolean;
  onClose: () => void;
  children: ReactNode;
  labelledBy?: string;
}) {
  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && onClose();
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);

  if (!open) return null;
  return (
    <div className="fixed inset-0 z-50 flex items-start justify-center px-4 pt-[12vh]">
      <div
        className="fade absolute inset-0 bg-[#0b0d12]/25 backdrop-blur-[2px]"
        onClick={onClose}
      />
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby={labelledBy}
        className="pop relative w-full max-w-xl overflow-hidden rounded-[var(--radius-card)] border border-hairline bg-surface shadow-[var(--shadow-pop)]"
      >
        {children}
      </div>
    </div>
  );
}
