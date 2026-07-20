import type { ReactNode } from "react";
import { healthTone } from "../../lib/theme";

/* ── Surfaces ────────────────────────────────────────────────
   One card. Thin hairline, soft raise, 14px radius, generous inner
   spacing. `interactive` adds a restrained lift on hover. */

export function Card({
  children,
  className = "",
  interactive = false,
  accent,
}: {
  children: ReactNode;
  className?: string;
  interactive?: boolean;
  /** A 2px identity stripe — used sparingly to give a section its colour. */
  accent?: "brand" | "deploy" | "telemetry" | "infra" | "crit";
}) {
  const stripe = accent
    ? {
        brand: "before:bg-brand",
        deploy: "before:bg-deploy",
        telemetry: "before:bg-telemetry",
        infra: "before:bg-infra",
        crit: "before:bg-crit",
      }[accent]
    : "";
  return (
    <div
      className={`relative overflow-hidden rounded-[var(--radius-card)] border border-hairline bg-surface shadow-[var(--shadow-raise)] ${
        accent
          ? `before:absolute before:inset-y-0 before:left-0 before:w-[2px] before:content-[''] ${stripe}`
          : ""
      } ${
        interactive
          ? "transition-all duration-150 hover:-translate-y-px hover:border-hairline-strong hover:shadow-[var(--shadow-hover)]"
          : ""
      } ${className}`}
    >
      {children}
    </div>
  );
}

/* ── Status vocabulary ──────────────────────────────────────
   Severity, lifecycle status, role and health each have exactly one
   representation across the whole product. */

const SEVERITY: Record<string, { dot: string; text: string; bg: string }> = {
  critical: { dot: "bg-crit", text: "text-[#b42318]", bg: "bg-[#fef3f2]" },
  high: { dot: "bg-[#ea580c]", text: "text-[#c2410c]", bg: "bg-[#fff7ed]" },
  medium: { dot: "bg-warn", text: "text-[#b45309]", bg: "bg-[#fffbeb]" },
  low: { dot: "bg-ink-3", text: "text-ink-2", bg: "bg-sunken" },
};

export function Severity({ level, dense = false }: { level: string; dense?: boolean }) {
  const s = SEVERITY[level] ?? SEVERITY.low;
  if (dense) {
    return (
      <span className="inline-flex items-center gap-1.5">
        <span className={`h-1.5 w-1.5 rounded-full ${s.dot}`} aria-hidden />
        <span className={`text-[13px] capitalize ${s.text}`}>{level}</span>
      </span>
    );
  }
  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[11px] font-medium capitalize ${s.bg} ${s.text}`}
    >
      <span className={`h-1.5 w-1.5 rounded-full ${s.dot}`} aria-hidden />
      {level}
    </span>
  );
}

export function StatusPill({ value }: { value: string }) {
  const open = value !== "resolved";
  return (
    <span
      className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[11px] font-medium capitalize ${
        open
          ? "border-hairline-strong bg-surface text-ink-2"
          : "border-transparent bg-sunken text-ink-3"
      }`}
    >
      {value}
    </span>
  );
}

export function RoleTag({ role }: { role: string }) {
  const source = role === "source";
  return (
    <span
      className={`rounded px-1.5 py-0.5 text-[11px] font-medium ${
        source ? "bg-[#fef3f2] text-[#b42318]" : "bg-sunken text-ink-3"
      }`}
    >
      {source ? "source" : "victim"}
    </span>
  );
}

export function HealthDot({
  health,
  size = 8,
}: {
  health: number | null | undefined;
  size?: number;
}) {
  const tone = healthTone(health);
  const cls = { ok: "bg-ok", warn: "bg-warn", crit: "bg-crit", unknown: "bg-ink-3" }[tone];
  const ring = { ok: "bg-ok/20", warn: "bg-warn/20", crit: "bg-crit/20", unknown: "bg-ink-3/20" }[
    tone
  ];
  return (
    <span className="relative inline-flex shrink-0 items-center justify-center" aria-hidden>
      <span className={`absolute rounded-full ${ring}`} style={{ width: size * 2, height: size * 2 }} />
      <span className={`rounded-full ${cls}`} style={{ width: size, height: size }} />
    </span>
  );
}

/** A quiet metadata tag: type labels, counts, versions. */
export function Tag({ children, tone = "neutral" }: { children: ReactNode; tone?: "neutral" | "deploy" | "telemetry" | "infra" }) {
  const tones = {
    neutral: "bg-sunken text-ink-2",
    deploy: "bg-[#eff6ff] text-[#1d4ed8]",
    telemetry: "bg-[#f5f3ff] text-[#6d28d9]",
    infra: "bg-[#f0fdfa] text-[#0f766e]",
  };
  return (
    <span
      className={`inline-flex items-center rounded-md px-1.5 py-0.5 font-mono text-[11px] ${tones[tone]}`}
    >
      {children}
    </span>
  );
}

/** Confidence rendered as a ring — honest, compact, and glanceable. */
export function ConfidenceRing({ value, label }: { value: number; label: string }) {
  const r = 15;
  const c = 2 * Math.PI * r;
  const pct = Math.max(0, Math.min(1, value));
  return (
    <div className="flex items-center gap-2.5">
      <svg width="38" height="38" viewBox="0 0 38 38" className="-rotate-90">
        <circle cx="19" cy="19" r={r} fill="none" stroke="var(--color-hairline)" strokeWidth="3.5" />
        <circle
          cx="19"
          cy="19"
          r={r}
          fill="none"
          stroke="var(--color-brand)"
          strokeWidth="3.5"
          strokeLinecap="round"
          strokeDasharray={c}
          strokeDashoffset={c * (1 - pct)}
          style={{ transition: "stroke-dashoffset 500ms cubic-bezier(.16,1,.3,1)" }}
        />
      </svg>
      <div className="leading-tight">
        <div className="text-sm font-medium text-ink">{label}</div>
        <div className="text-[11px] text-ink-3 tnum">{pct.toFixed(2)} confidence</div>
      </div>
    </div>
  );
}
