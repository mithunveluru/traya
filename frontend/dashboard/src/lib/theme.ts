// One source of truth for colour, shared by DOM (Tailwind classes below) and
// canvas/SVG (React Flow, the D3 replay) which need raw values.
//
// Palette discipline: slate neutrals carry the interface; indigo is the only
// accent and means "interactive"; red/amber/emerald are reserved for state and
// never used decoratively.
export const color = {
  canvas: "#f8fafc", // slate-50   page
  surface: "#ffffff", //            panels, rows
  border: "#e2e8f0", // slate-200  hairlines
  borderStrong: "#cbd5e1", // slate-300
  ink: "#0f172a", // slate-900  primary text
  text: "#334155", // slate-700  body
  muted: "#64748b", // slate-500  secondary
  faint: "#94a3b8", // slate-400  tertiary, axes
  accent: "#4f46e5", // indigo-600 links, selection, series
  accentSoft: "#eef2ff", // indigo-50
  critical: "#dc2626", // red-600
  warning: "#d97706", // amber-600
  healthy: "#059669", // emerald-600
} as const;

export type Tone = "healthy" | "warning" | "critical" | "unknown";

export function healthTone(health: number | null | undefined): Tone {
  if (health == null) return "unknown";
  if (health >= 0.9) return "healthy";
  return health >= 0.6 ? "warning" : "critical";
}

export function healthColor(health: number | null | undefined): string {
  const tone = healthTone(health);
  if (tone === "healthy") return color.healthy;
  if (tone === "warning") return color.warning;
  if (tone === "critical") return color.critical;
  return color.faint;
}

export const SEVERITY_RANK: Record<string, number> = {
  critical: 4,
  high: 3,
  medium: 2,
  low: 1,
};
