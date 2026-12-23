import { useState } from "react";
import { LineChart } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { api } from "../api";
import { Card, CardSkeleton, EmptyState, ErrorState, PageHeader } from "../components/ui";
import { RangeSelect, Select, ServiceSelect, rangeWindow } from "../components/explore/Filters";
import MetricChart from "../components/explore/MetricChart";

/** Plot any ingested metric over a window, one line per emitting service. */
export default function Metrics() {
  const [selected, setSelected] = useState("");
  const [service, setService] = useState("");
  const [range, setRange] = useState("1h");

  const namesQuery = useQuery({
    queryKey: ["metric-names", service],
    queryFn: () => api.metricNames(service).then((r) => r.data),
  });
  const names = namesQuery.data ?? [];
  // keep the current selection if it survives the service filter
  const name = selected && names.includes(selected) ? selected : (names[0] ?? "");

  const seriesQuery = useQuery({
    // the window is resolved at fetch time, so "now" stays now; keying on the
    // range label rather than the resolved bounds keeps the cache useful
    queryKey: ["metric-series", name, service, range],
    queryFn: () => api.metricSeries({ name, service, ...rangeWindow(range) }),
    enabled: Boolean(name),
  });

  const series = name ? (seriesQuery.data?.series ?? null) : [];
  const bucket = seriesQuery.data?.bucket_seconds ?? null;
  const error = namesQuery.error ?? seriesQuery.error;

  return (
    <div>
      <PageHeader
        title="Metrics"
        description="Every metric name Traya has ingested, plotted over a window. Detection runs a robust z-score against the median of this same series, so what you see here is what the detector sees."
      />

      <div className="mb-4 flex flex-wrap items-center gap-2">
        <ServiceSelect value={service} onChange={setService} />
        <Select
          ariaLabel="Metric"
          value={name}
          onChange={setSelected}
          className="w-72"
          options={
            names.length === 0
              ? [{ value: "", label: "No metrics ingested" }]
              : names.map((n) => ({ value: n, label: n }))
          }
        />
        <RangeSelect value={range} onChange={setRange} />
        {bucket !== null && series !== null && series.length > 0 && (
          <span className="text-[12.5px] text-ink-3">{bucket}s buckets</span>
        )}
      </div>

      {error ? (
        <ErrorState>{String(error)}</ErrorState>
      ) : series === null ? (
        <CardSkeleton height={320} />
      ) : series.length === 0 ? (
        <EmptyState
          icon={<LineChart size={20} />}
          title={name ? "No samples in this window" : "No metrics ingested yet"}
          description="Metrics arrive over OTLP through the gateway. Widen the range, or check that the service is exporting to /v1/metrics."
        />
      ) : (
        <Card className="p-4">
          <MetricChart series={series} />
        </Card>
      )}
    </div>
  );
}
