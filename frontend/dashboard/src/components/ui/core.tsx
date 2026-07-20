import type { ButtonHTMLAttributes, ReactNode } from "react";
import { Search, X } from "lucide-react";

/* ── Buttons ─────────────────────────────────────────────────
   Three intents only. Every button in the product is one of these. */

type Variant = "primary" | "secondary" | "ghost" | "danger";
type Size = "sm" | "md";

const VARIANT: Record<Variant, string> = {
  primary:
    "bg-brand text-white shadow-[var(--shadow-raise)] hover:bg-brand-2 active:translate-y-px",
  secondary:
    "bg-surface text-ink border border-hairline-strong shadow-[var(--shadow-raise)] hover:bg-sunken active:translate-y-px",
  ghost: "text-ink-2 hover:bg-sunken hover:text-ink",
  danger: "bg-crit text-white hover:brightness-110 active:translate-y-px",
};

const SIZE: Record<Size, string> = {
  sm: "h-8 px-2.5 text-[13px] gap-1.5",
  md: "h-9 px-3.5 text-sm gap-2",
};

export function Button({
  children,
  variant = "secondary",
  size = "md",
  className = "",
  ...rest
}: {
  children: ReactNode;
  variant?: Variant;
  size?: Size;
} & ButtonHTMLAttributes<HTMLButtonElement>) {
  return (
    <button
      className={`inline-flex select-none items-center justify-center rounded-[var(--radius-control)] font-medium transition-all duration-150 disabled:pointer-events-none disabled:opacity-50 ${VARIANT[variant]} ${SIZE[size]} ${className}`}
      {...rest}
    >
      {children}
    </button>
  );
}

export function IconButton({
  children,
  label,
  className = "",
  ...rest
}: { children: ReactNode; label: string } & ButtonHTMLAttributes<HTMLButtonElement>) {
  return (
    <button
      aria-label={label}
      title={label}
      className={`inline-flex h-8 w-8 items-center justify-center rounded-[var(--radius-control)] text-ink-2 transition-colors hover:bg-sunken hover:text-ink ${className}`}
      {...rest}
    >
      {children}
    </button>
  );
}

/* ── Inputs ──────────────────────────────────────────────── */

export function Input({
  value,
  onChange,
  placeholder,
  ariaLabel,
  className = "",
}: {
  value: string;
  onChange: (v: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  className?: string;
}) {
  return (
    <input
      className={`h-9 rounded-[var(--radius-control)] border border-hairline-strong bg-surface px-3 text-sm text-ink shadow-[var(--shadow-raise)] transition-shadow placeholder:text-ink-3 hover:border-[#c6cbd4] ${className}`}
      placeholder={placeholder}
      aria-label={ariaLabel}
      value={value}
      onChange={(e) => onChange(e.target.value)}
    />
  );
}

export function SearchField({
  value,
  onChange,
  placeholder = "Search",
  ariaLabel = "Search",
  className = "",
}: {
  value: string;
  onChange: (v: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  className?: string;
}) {
  return (
    <div className={`relative ${className}`}>
      <Search
        size={14}
        className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-ink-3"
      />
      <input
        className="h-9 w-full rounded-[var(--radius-control)] border border-hairline-strong bg-surface pl-8 pr-8 text-sm text-ink shadow-[var(--shadow-raise)] placeholder:text-ink-3 hover:border-[#c6cbd4]"
        placeholder={placeholder}
        aria-label={ariaLabel}
        value={value}
        onChange={(e) => onChange(e.target.value)}
      />
      {value && (
        <button
          aria-label="Clear search"
          onClick={() => onChange("")}
          className="absolute right-2 top-1/2 -translate-y-1/2 text-ink-3 hover:text-ink"
        >
          <X size={14} />
        </button>
      )}
    </div>
  );
}

/* ── Segmented control ───────────────────────────────────── */

export function Segmented<T extends string>({
  options,
  value,
  onChange,
}: {
  options: { value: T; label: string; count?: number }[];
  value: T;
  onChange: (v: T) => void;
}) {
  return (
    <div
      role="tablist"
      className="inline-flex h-9 items-center gap-0.5 rounded-[var(--radius-control)] border border-hairline bg-sunken p-1"
    >
      {options.map((option) => {
        const active = option.value === value;
        return (
          <button
            key={option.value}
            role="tab"
            aria-selected={active}
            onClick={() => onChange(option.value)}
            className={`h-7 rounded-[6px] px-2.5 text-[13px] transition-all ${
              active
                ? "bg-surface font-medium text-ink shadow-[var(--shadow-raise)]"
                : "text-ink-2 hover:text-ink"
            }`}
          >
            {option.label}
            {option.count !== undefined && (
              <span className={`ml-1.5 tnum ${active ? "text-ink-3" : "text-ink-3"}`}>
                {option.count}
              </span>
            )}
          </button>
        );
      })}
    </div>
  );
}

export function Kbd({ children }: { children: ReactNode }) {
  return (
    <kbd className="rounded border border-hairline-strong bg-surface px-1.5 py-0.5 font-sans text-[11px] font-medium text-ink-3 shadow-[0_1px_0_rgba(18,22,33,.05)]">
      {children}
    </kbd>
  );
}
