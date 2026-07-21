import { useCallback, useEffect, useState } from "react";
import { LineChart } from "lucide-react";
import { api, type ReplaySeries } from "../api";
import { Card, CardSkeleton, EmptyState, ErrorState, PageHeader } from "../components/ui";
import { RangeSelect, Select, ServiceSelect, rangeWindow } from "../components/explore/Filters";
import MetricChart from "../components/explore/MetricChart";

/** Plot any ingested metric over a window, one line per emitting service. */
export default function Metrics() {
  const [names, setNames] = useState<string[]>([]);
  const [name, setName] = useState("");
  const [service, setService] = useState("");
  const [range, setRange] = useState("1h");
  const [series, setSeries] = useState<ReplaySeries[] | null>(null);
  const [bucket, setBucket] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    api
      .metricNames(service)
      .then((r) => {
        setNames(r.data);
        // keep the current selection if it survives the service filter
        setName((current) => (current && r.data.includes(current) ? current : (r.data[0] ?? "")));
      })
      .catch((e) => setError(String(e)));
  }, [service]);

  const load = useCallback(() => {
    if (!name) {
      setSeries([]);
      return;
    }
    setSeries(null);
    setError(null);
    api
      .metricSeries({ name, service, ...rangeWindow(range) })
      .then((r) => {
        setSeries(r.series);
        setBucket(r.bucket_seconds);
      })
      .catch((e) => setError(String(e)));
  }, [name, service, range]);

  useEffect(load, [load]);

  return (
    <div className="rise">
      <PageHeader
        title="Metrics"
        description="Every metric name Traya has ingested, plotted over a window. Detection runs a robust z-score against the median of this same series, so what you see here is what the detector sees."
      />

      <div className="mb-4 flex flex-wrap items-center gap-2">
        <ServiceSelect value={service} onChange={setService} />
        <Select
          ariaLabel="Metric"
          value={name}
          onChange={setName}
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
        <ErrorState>{error}</ErrorState>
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
