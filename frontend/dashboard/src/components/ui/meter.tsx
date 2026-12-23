import { cn } from "@/lib/utils";
import { healthColor } from "@/lib/theme";

/**
 * A proportion as a bar. Three places drew this by hand — the service list,
 * the dependency node and the ranked-candidate score — with three different
 * widths and two different colour rules.
 *
 * It is a real `<meter>`-shaped thing semantically, so it carries the ARIA
 * that a bare pair of divs never did.
 */
export function Meter({
  value,
  label,
  tone = "brand",
  width = "w-14",
  className,
}: {
  /** 0–1. */
  value: number | null | undefined;
  /** Accessible name — what this proportion measures. */
  label: string;
  /** `health` derives red/amber/green from the value; `brand` is neutral weight. */
  tone?: "brand" | "health";
  width?: string;
  className?: string;
}) {
  const pct = value == null ? 0 : Math.max(0, Math.min(1, value));
  return (
    <div
      role="meter"
      aria-label={label}
      aria-valuenow={value == null ? undefined : Math.round(pct * 100)}
      aria-valuemin={0}
      aria-valuemax={100}
      className={cn("h-1 overflow-hidden rounded-full bg-sunken", width, className)}
    >
      <div
        className="h-full rounded-full transition-[width] duration-500"
        style={{
          width: `${Math.max(pct * 100, value ? 3 : 0)}%`,
          background: tone === "health" ? healthColor(value) : "var(--color-brand)",
        }}
      />
    </div>
  );
}
