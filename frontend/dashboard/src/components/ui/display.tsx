import type { ReactNode } from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { CheckCircle2, CircleDashed, CircleDot } from "lucide-react";
import { cn } from "@/lib/utils";
import { healthTone } from "../../lib/theme";

/* ── Surfaces ────────────────────────────────────────────────
   One card. Thin hairline, soft raise, 14px radius. `interactive`
   adds a restrained lift on hover. */

const cardVariants = cva(
  "relative overflow-hidden rounded-[var(--radius-card)] border border-hairline bg-surface shadow-[var(--shadow-raise)]",
  {
    variants: {
      /** A 2px identity stripe — used sparingly to give a section its colour. */
      accent: {
        none: "",
        brand: "before:bg-brand",
        deploy: "before:bg-deploy",
        telemetry: "before:bg-telemetry",
        infra: "before:bg-infra",
        crit: "before:bg-crit",
      },
      interactive: {
        true: "transition-all duration-150 hover:-translate-y-px hover:border-hairline-strong hover:shadow-[var(--shadow-hover)]",
        false: "",
      },
    },
    compoundVariants: [
      {
        accent: ["brand", "deploy", "telemetry", "infra", "crit"],
        class: "before:absolute before:inset-y-0 before:left-0 before:w-[2px] before:content-['']",
      },
    ],
    defaultVariants: { accent: "none", interactive: false },
  },
);

export function Card({
  children,
  className,
  interactive = false,
  accent = "none",
}: {
  children: ReactNode;
  className?: string;
} & VariantProps<typeof cardVariants>) {
  return <div className={cn(cardVariants({ accent, interactive }), className)}>{children}</div>;
}

/* ── Severity ────────────────────────────────────────────────
   A level meter, not a coloured pill: four ascending bars where the
   filled count *is* the magnitude. Readable at a glance in a dense
   table, and the shape carries the meaning even without colour. */

/* The ramp runs rose → red and deliberately skips orange: terracotta is the
   interactive accent, so an orange severity would read as a control. Bar
   count carries the magnitude regardless of hue. */
const LEVEL: Record<string, { bars: number; color: string; text: string }> = {
  critical: { bars: 4, color: "var(--color-crit)", text: "text-[#991b1b]" },
  high: { bars: 3, color: "#be123c", text: "text-[#9f1239]" },
  medium: { bars: 2, color: "var(--color-warn)", text: "text-[#854d0e]" },
  low: { bars: 1, color: "var(--color-ink-3)", text: "text-ink-3" },
};

export function SeverityMeter({ level, size = 12 }: { level: string; size?: number }) {
  const { bars, color } = LEVEL[level] ?? LEVEL.low;
  const unit = size / 4.6;
  return (
    <svg
      width={size * 1.18}
      height={size}
      viewBox={`0 0 ${size * 1.18} ${size}`}
      aria-hidden
      className="shrink-0"
    >
      {[0, 1, 2, 3].map((i) => {
        const h = (i + 1) * (size / 4.4);
        return (
          <rect
            key={i}
            x={i * unit * 1.35}
            y={size - h}
            width={unit * 0.85}
            height={h}
            rx={unit * 0.28}
            fill={i < bars ? color : "var(--color-hairline-strong)"}
          />
        );
      })}
    </svg>
  );
}

export function Severity({ level, dense = false }: { level: string; dense?: boolean }) {
  const { text } = LEVEL[level] ?? LEVEL.low;
  return (
    <span className="inline-flex items-center gap-1.5" title={`${level} severity`}>
      <SeverityMeter level={level} size={dense ? 11 : 12} />
      <span
        className={`capitalize ${dense ? "text-[12px]" : "text-[13px] font-medium"} ${
          dense ? "text-ink-2" : text
        }`}
      >
        {level}
      </span>
    </span>
  );
}

/* ── Lifecycle status ────────────────────────────────────────
   Icon plus plain text, the way a version-control UI states a state. */

export function Status({ value }: { value: string }) {
  const resolved = value === "resolved";
  const analysing = value === "correlating" || value === "watching" || value === "suspected";
  const Icon = resolved ? CheckCircle2 : analysing ? CircleDashed : CircleDot;
  return (
    <span
      className={`inline-flex items-center gap-1.5 text-[12.5px] capitalize ${
        resolved ? "text-ink-3" : "text-ink-2"
      }`}
    >
      <Icon size={13} className={resolved ? "text-ok" : analysing ? "text-ink-3" : "text-brand"} />
      {value}
    </span>
  );
}

/* ── Role ────────────────────────────────────────────────────
   Source is the thing to look at; victim is context. Weight and
   colour say that — no chip required. */

export function RoleTag({ role }: { role: string }) {
  const source = role === "source";
  return (
    <span
      className={`text-[11.5px] ${source ? "font-medium text-crit" : "text-ink-3"}`}
      title={source ? "Where the failure originates" : "Affected by the failure"}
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
      <span
        className={`absolute rounded-full ${ring}`}
        style={{ width: size * 2, height: size * 2 }}
      />
      <span className={`rounded-full ${cls}`} style={{ width: size, height: size }} />
    </span>
  );
}

/** Versions and identifiers: monospace text, no container. */
export function Tag({
  children,
  tone = "neutral",
}: {
  children: ReactNode;
  tone?: "neutral" | "deploy" | "telemetry" | "infra";
}) {
  const tones = {
    neutral: "text-ink-2",
    deploy: "text-deploy",
    telemetry: "text-telemetry",
    infra: "text-infra",
  };
  return <span className={`font-mono text-[11.5px] ${tones[tone]}`}>{children}</span>;
}

/** Confidence rendered as a ring — honest, compact, glanceable. */
export function ConfidenceRing({ value, label }: { value: number; label: string }) {
  const r = 15;
  const c = 2 * Math.PI * r;
  const pct = Math.max(0, Math.min(1, value));
  return (
    <div className="flex items-center gap-2.5">
      <svg width="38" height="38" viewBox="0 0 38 38" className="-rotate-90">
        <circle
          cx="19"
          cy="19"
          r={r}
          fill="none"
          stroke="var(--color-hairline)"
          strokeWidth="3.5"
        />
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
