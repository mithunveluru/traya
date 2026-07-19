const SEVERITY_STYLES: Record<string, string> = {
  critical: "bg-red-950 text-red-400 border-red-900",
  high: "bg-orange-950 text-orange-400 border-orange-900",
  medium: "bg-amber-950 text-amber-400 border-amber-900",
  low: "bg-neutral-800 text-neutral-400 border-neutral-700",
};

export function SeverityBadge({ severity }: { severity: string }) {
  return (
    <span
      className={`rounded border px-2 py-0.5 text-xs font-semibold uppercase ${SEVERITY_STYLES[severity] ?? SEVERITY_STYLES.low}`}
    >
      {severity}
    </span>
  );
}

export function RoleChip({ role }: { role: string }) {
  const style =
    role === "source"
      ? "bg-red-950 text-red-400 border-red-900"
      : "bg-sky-950 text-sky-400 border-sky-900";
  return <span className={`rounded-full border px-2 py-0.5 text-xs ${style}`}>{role}</span>;
}

export function StatusDot({ health }: { health: number | null }) {
  const color =
    health == null
      ? "bg-neutral-600"
      : health >= 0.9
        ? "bg-emerald-500"
        : health >= 0.6
          ? "bg-amber-500"
          : "bg-red-500";
  return <span className={`inline-block h-2.5 w-2.5 rounded-full ${color}`} />;
}

export function healthColor(health: number): string {
  return health >= 0.9 ? "#10b981" : health >= 0.6 ? "#f59e0b" : "#ef4444";
}
