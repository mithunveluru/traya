// Raw values for canvas/SVG (React Flow, D3), mirroring the CSS tokens so the
// charts and the chrome can never drift apart.
export const color = {
  ground: "#fafafb",
  surface: "#ffffff",
  sunken: "#f5f6f8",
  hairline: "#e8eaee",
  hairlineStrong: "#d7dbe2",
  ink: "#14161b",
  ink2: "#4e5462",
  ink3: "#858b99",
  brand: "#4f46e5",
  deploy: "#2563eb",
  telemetry: "#7c3aed",
  infra: "#0d9488",
  ok: "#15a34a",
  warn: "#d97706",
  crit: "#dc2626",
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
export const SERIES = [color.brand, color.telemetry, color.infra, color.deploy, "#be185d"];
