import { useQuery } from "@tanstack/react-query";
import { api } from "../../api";
import { qk } from "../../lib/queryClient";
import { Select } from "../ui/select";

export { Select };

/**
 * Shared explorer controls. The three explorers differ in what they render,
 * not in how they are scoped, so service and time range live here.
 */

export const RANGES: { value: string; label: string; minutes: number }[] = [
  { value: "15m", label: "15m", minutes: 15 },
  { value: "1h", label: "1h", minutes: 60 },
  { value: "6h", label: "6h", minutes: 360 },
  { value: "24h", label: "24h", minutes: 1440 },
];

/** ISO bounds for a range key, recomputed per query so "now" stays now. */
export function rangeWindow(value: string): { from: string; to: string } {
  const minutes = RANGES.find((r) => r.value === value)?.minutes ?? 60;
  const to = new Date();
  return { from: new Date(to.getTime() - minutes * 60_000).toISOString(), to: to.toISOString() };
}

/** Service picker sourced from the registry, so it only offers real services. */
export function ServiceSelect({
  value,
  onChange,
}: {
  value: string;
  onChange: (v: string) => void;
}) {
  // shares the registry with the sidebar and the palette rather than fetching
  // its own copy on every explorer page
  const { data } = useQuery({
    queryKey: qk.services,
    queryFn: () => api.services().then((r) => r.data),
  });
  // an empty picker degrades to "All services", it must not break the page
  const names = (data ?? []).map((s) => s.name).sort();

  return (
    <Select
      ariaLabel="Service"
      value={value}
      onChange={onChange}
      className="w-44"
      options={[
        { value: "", label: "All services" },
        ...names.map((name) => ({ value: name, label: name })),
      ]}
    />
  );
}

export function RangeSelect({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  return (
    <Select
      ariaLabel="Time range"
      value={value}
      onChange={onChange}
      className="w-24"
      options={RANGES.map((r) => ({ value: r.value, label: `Last ${r.label}` }))}
    />
  );
}
