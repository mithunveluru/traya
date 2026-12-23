import type { ReactNode } from "react";
import * as ToggleGroup from "@radix-ui/react-toggle-group";
import { Search, X } from "lucide-react";
import { cn } from "@/lib/utils";
import { Input } from "./input";

/* Button, Input and Dialog live in their own files as CVA/Radix primitives.
   What remains here are the composed controls built on top of them. */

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
    <div className={cn("relative", className)}>
      <Search
        size={14}
        className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-ink-3"
      />
      <Input
        value={value}
        onChange={onChange}
        placeholder={placeholder}
        ariaLabel={ariaLabel}
        className="w-full pl-8 pr-8"
      />
      {value && (
        <button
          type="button"
          aria-label="Clear search"
          onClick={() => onChange("")}
          className="absolute right-2 top-1/2 -translate-y-1/2 text-ink-3 transition-colors hover:text-ink"
        >
          <X size={14} />
        </button>
      )}
    </div>
  );
}

/* ── Segmented control ─────────────────────────────────────
   Radix ToggleGroup, not role="tablist" — these filters select a set, they
   do not reveal tab panels, and the old roles promised a panel that never
   existed. Arrow-key roving focus comes from the primitive. */

export function Segmented<T extends string>({
  options,
  value,
  onChange,
  ariaLabel = "Filter",
}: {
  options: { value: T; label: string; count?: number }[];
  value: T;
  onChange: (v: T) => void;
  ariaLabel?: string;
}) {
  return (
    <ToggleGroup.Root
      type="single"
      value={value}
      onValueChange={(next) => next && onChange(next as T)}
      aria-label={ariaLabel}
      className="inline-flex h-9 items-center gap-0.5 rounded-[var(--radius-control)] border border-hairline bg-sunken p-1"
    >
      {options.map((option) => (
        <ToggleGroup.Item
          key={option.value}
          value={option.value}
          className={cn(
            "h-7 rounded-[6px] px-2.5 text-[13px] transition-all",
            "data-[state=off]:text-ink-2 data-[state=off]:hover:text-ink",
            "data-[state=on]:bg-surface data-[state=on]:font-medium data-[state=on]:text-ink data-[state=on]:shadow-[var(--shadow-raise)]",
          )}
        >
          {option.label}
          {option.count !== undefined && (
            <span className="ml-1.5 tnum text-ink-3">{option.count}</span>
          )}
        </ToggleGroup.Item>
      ))}
    </ToggleGroup.Root>
  );
}

export function Kbd({ children }: { children: ReactNode }) {
  return (
    <kbd className="rounded border border-control-border bg-surface px-1.5 py-0.5 font-sans text-[11px] font-medium text-ink-3 shadow-[0_1px_0_rgba(58,44,28,.06)]">
      {children}
    </kbd>
  );
}
