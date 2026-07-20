export function shortTime(iso: string | null): string {
  if (!iso) {
    return "—";
  }
  return new Date(iso).toISOString().slice(11, 19) + "Z";
}

/** "4m", "2h", "3d" — an engineer scanning a list wants age, not a timestamp. */
export function relativeTime(iso: string | null): string {
  if (!iso) {
    return "—";
  }
  const seconds = Math.max(0, (Date.now() - Date.parse(iso)) / 1000);
  if (seconds < 60) return `${Math.floor(seconds)}s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}h`;
  return `${Math.floor(seconds / 86400)}d`;
}

export function shortValue(value: number): string {
  if (Math.abs(value) >= 1000) {
    return `${(value / 1000).toFixed(1)}k`;
  }
  return Math.abs(value) >= 10 ? value.toFixed(0) : value.toFixed(2);
}
