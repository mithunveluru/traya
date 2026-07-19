export function shortTime(iso: string | null): string {
  if (!iso) {
    return "—";
  }
  return new Date(iso).toISOString().slice(11, 19) + "Z";
}

export function shortValue(value: number): string {
  if (Math.abs(value) >= 1000) {
    return `${(value / 1000).toFixed(1)}k`;
  }
  return Math.abs(value) >= 10 ? value.toFixed(0) : value.toFixed(2);
}
