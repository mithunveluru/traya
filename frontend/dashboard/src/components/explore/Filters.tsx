import { useEffect, useState } from "react";
import { api } from "../../api";

/**
 * Shared explorer controls. The three explorers differ in what they render,
 * not in how they are scoped, so service and time range live here.
 */

export const RANGES: { value: string; label: string; minutes: number }[] = [
  { value: "15m", label: "15m", minutes: 15 },
  { value: "1h", label: "1h", minutes: 60 },
  { value: "6h", label: "6h", minutes: 360 },
  { value: "24h", label: "24h", minutes: 1440 },
];

/** ISO bounds for a range key, recomputed per query so "now" stays now. */
export function rangeWindow(value: string): { from: string; to: string } {
  const minutes = RANGES.find((r) => r.value === value)?.minutes ?? 60;
  const to = new Date();
  return { from: new Date(to.getTime() - minutes * 60_000).toISOString(), to: to.toISOString() };
}

const CONTROL =
  "h-9 rounded-[var(--radius-control)] border border-hairline-strong bg-surface px-2.5 text-sm text-ink shadow-[var(--shadow-raise)] hover:border-[#c6cbd4]";

export function Select({
  value,
  onChange,
  options,
  ariaLabel,
  className = "",
}: {
  value: string;
  onChange: (v: string) => void;
  options: { value: string; label: string }[];
  ariaLabel: string;
  className?: string;
}) {
  return (
    <select
      aria-label={ariaLabel}
      value={value}
      onChange={(e) => onChange(e.target.value)}
      className={`${CONTROL} ${className}`}
    >
      {options.map((option) => (
        <option key={option.value} value={option.value}>
          {option.label}
        </option>
      ))}
    </select>
  );
}

/** Service picker sourced from the registry, so it only offers real services. */
export function ServiceSelect({
  value,
  onChange,
}: {
  value: string;
  onChange: (v: string) => void;
}) {
  const [names, setNames] = useState<string[]>([]);

  useEffect(() => {
    api
      .services()
      .then((r) => setNames(r.data.map((s) => s.name).sort()))
      // an empty picker degrades to "All services", it must not break the page
      .catch(() => setNames([]));
  }, []);

  return (
    <Select
      ariaLabel="Service"
      value={value}
      onChange={onChange}
      className="w-44"
      options={[
        { value: "", label: "All services" },
        ...names.map((name) => ({ value: name, label: name })),
      ]}
    />
  );
}

export function RangeSelect({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  return (
    <Select
      ariaLabel="Time range"
      value={value}
      onChange={onChange}
      className="w-24"
      options={RANGES.map((r) => ({ value: r.value, label: `Last ${r.label}` }))}
    />
  );
}
