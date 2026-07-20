import type { ReactNode } from "react";
import { healthTone } from "../lib/theme";

// The whole component vocabulary lives here so the app has one design
// language: one radius, one border, one accent, one text scale.

export function Panel({ children, className = "" }: { children: ReactNode; className?: string }) {
  return (
    <div className={`rounded-md border border-slate-200 bg-white ${className}`}>{children}</div>
  );
}

export function SectionTitle({ children, action }: { children: ReactNode; action?: ReactNode }) {
  return (
    <div className="mb-2 flex items-baseline justify-between gap-4">
      <h2 className="text-sm font-medium text-slate-900">{children}</h2>
      {action}
    </div>
  );
}

/** Severity reads as a word, not a colour block — colour only underlines it. */
export function Severity({ level }: { level: string }) {
  const tone: Record<string, string> = {
    critical: "text-red-700 bg-red-50 ring-red-200",
    high: "text-orange-700 bg-orange-50 ring-orange-200",
    medium: "text-amber-700 bg-amber-50 ring-amber-200",
    low: "text-slate-600 bg-slate-50 ring-slate-200",
  };
  return (
    <span
      className={`inline-flex rounded px-1.5 py-0.5 text-xs font-medium capitalize ring-1 ring-inset ${
        tone[level] ?? tone.low
      }`}
    >
      {level}
    </span>
  );
}

/** Status of an incident's lifecycle — quiet by design; severity carries urgency. */
export function Status({ value }: { value: string }) {
  const open = value !== "resolved";
  return (
    <span className={`text-xs capitalize ${open ? "text-slate-600" : "text-slate-400"}`}>
      {value}
    </span>
  );
}

export function Role({ role }: { role: string }) {
  const isSource = role === "source";
  return (
    <span
      className={`rounded px-1.5 py-0.5 text-xs ring-1 ring-inset ${
        isSource ? "text-red-700 bg-red-50 ring-red-200" : "text-slate-600 bg-slate-50 ring-slate-200"
      }`}
    >
      {role}
    </span>
  );
}

export function HealthDot({ health }: { health: number | null | undefined }) {
  const tone = healthTone(health);
  const cls = {
    healthy: "bg-emerald-500",
    warning: "bg-amber-500",
    critical: "bg-red-500",
    unknown: "bg-slate-300",
  }[tone];
  return <span className={`inline-block h-2 w-2 shrink-0 rounded-full ${cls}`} aria-hidden />;
}

type ButtonProps = {
  children: ReactNode;
  onClick?: () => void;
  variant?: "default" | "primary";
  type?: "button" | "submit";
};

export function Button({ children, onClick, variant = "default", type = "button" }: ButtonProps) {
  const base =
    "inline-flex items-center rounded-md px-3 py-1.5 text-sm font-medium transition-colors";
  const styles =
    variant === "primary"
      ? "bg-indigo-600 text-white hover:bg-indigo-700"
      : "border border-slate-300 bg-white text-slate-700 hover:bg-slate-50";
  return (
    <button type={type} className={`${base} ${styles}`} onClick={onClick}>
      {children}
    </button>
  );
}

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
      className={`rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 placeholder:text-slate-400 ${className}`}
      placeholder={placeholder}
      aria-label={ariaLabel}
      value={value}
      onChange={(e) => onChange(e.target.value)}
    />
  );
}

/** Segmented filter — replaces separate page sections for the same data. */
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
    <div className="inline-flex rounded-md border border-slate-300 bg-white p-0.5">
      {options.map((option) => (
        <button
          key={option.value}
          onClick={() => onChange(option.value)}
          className={`rounded px-2.5 py-1 text-sm transition-colors ${
            value === option.value
              ? "bg-slate-100 font-medium text-slate-900"
              : "text-slate-600 hover:text-slate-900"
          }`}
        >
          {option.label}
          {option.count !== undefined && (
            <span className="ml-1.5 text-xs text-slate-400 tnum">{option.count}</span>
          )}
        </button>
      ))}
    </div>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return (
    <Panel className="px-4 py-8 text-center text-sm text-slate-500">{children}</Panel>
  );
}

export function Loading({ what }: { what: string }) {
  return <p className="py-8 text-sm text-slate-500">Loading {what}…</p>;
}

export function ErrorNote({ children }: { children: ReactNode }) {
  return (
    <Panel className="px-4 py-3 text-sm text-red-700">
      <span className="font-medium">Couldn’t load. </span>
      {children}
    </Panel>
  );
}
