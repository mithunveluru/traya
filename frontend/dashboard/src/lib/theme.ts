// Raw values for canvas/SVG (React Flow, D3), mirroring the CSS tokens so the
// charts and the chrome can never drift apart.
export const color = {
  ground: "#f8f7f4",
  surface: "#fffefc",
  sunken: "#f2f0eb",
  hairline: "#ddd6c8",
  hairlineStrong: "#cabfa9",
  controlBorder: "#9c9382",
  ink: "#1f2937",
  ink2: "#4b5563",
  ink3: "#676d7b",
  brand: "#9a3412",
  deploy: "#0369a1",
  telemetry: "#6d28d9",
  infra: "#0f766e",
  ok: "#166534",
  warn: "#a16207",
  crit: "#b91c1c",
} as const;

export type Tone = "ok" | "warn" | "crit" | "unknown";

export function healthTone(health: number | null | undefined): Tone {
  if (health == null) return "unknown";
  if (health >= 0.9) return "ok";
  return health >= 0.6 ? "warn" : "crit";
}

export function healthColor(health: number | null | undefined): string {
  const tone = healthTone(health);
  return tone === "ok"
    ? color.ok
    : tone === "warn"
      ? color.warn
      : tone === "crit"
        ? color.crit
        : color.ink3;
}

export const SEVERITY_RANK: Record<string, number> = {
  critical: 4,
  high: 3,
  medium: 2,
  low: 1,
};

/** Series palette for charts — sequenced for distinguishability, never rainbow. */
export const SERIES = [color.brand, color.telemetry, color.infra, color.deploy, "#a21caf"];
