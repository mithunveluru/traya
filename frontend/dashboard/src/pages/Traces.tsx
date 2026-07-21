import { useCallback, useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, Waypoints } from "lucide-react";
import { api, type Span, type TraceSummary } from "../api";
import {
  Card,
  CardSkeleton,
  EmptyState,
  ErrorState,
  PageHeader,
  Table,
  TableSkeleton,
  Td,
  Th,
  Tr,
} from "../components/ui";
import { RangeSelect, Select, ServiceSelect, rangeWindow } from "../components/explore/Filters";
import TraceWaterfall from "../components/explore/TraceWaterfall";
import { shortTime } from "../lib/format";

const STATUSES = [
  { value: "", label: "Any status" },
  { value: "error", label: "Errors only" },
];

const DURATIONS = [
  { value: "", label: "Any duration" },
  { value: "100", label: "> 100ms" },
  { value: "500", label: "> 500ms" },
  { value: "1000", label: "> 1s" },
];

/** Trace search, or one trace's span waterfall when a trace ID is routed. */
export default function Traces() {
  const { traceId } = useParams();
  return traceId ? <TraceDetail traceId={traceId} /> : <TraceSearch />;
}

function TraceSearch() {
  const [rows, setRows] = useState<TraceSummary[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [service, setService] = useState("");
  const [status, setStatus] = useState("");
  const [minDuration, setMinDuration] = useState("");
  const [range, setRange] = useState("1h");

  const load = useCallback(() => {
    setRows(null);
    setError(null);
    api
      .traces({
        service,
        status,
        min_duration_ms: minDuration ? Number(minDuration) : undefined,
        ...rangeWindow(range),
      })
      .then((r) => setRows(r.data))
      .catch((e) => setError(String(e)));
  }, [service, status, minDuration, range]);

  useEffect(load, [load]);

  return (
    <div className="rise">
      <PageHeader
        title="Traces"
        description="Search request traces by service, status and duration. Opening one shows its span waterfall — which hop was slow, and which one actually errored, is the question traces exist to answer."
      />

      <div className="mb-4 flex flex-wrap items-center gap-2">
        <ServiceSelect value={service} onChange={setService} />
        <Select
          ariaLabel="Status"
          value={status}
          onChange={setStatus}
          options={STATUSES}
          className="w-36"
        />
        <Select
          ariaLabel="Minimum duration"
          value={minDuration}
          onChange={setMinDuration}
          options={DURATIONS}
          className="w-36"
        />
        <RangeSelect value={range} onChange={setRange} />
      </div>

      {error ? (
        <ErrorState>{error}</ErrorState>
      ) : rows === null ? (
        <TableSkeleton rows={6} cols={5} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<Waypoints size={20} />}
          title="No traces in this window"
          description="Traces arrive over OTLP. Widen the range or relax the filters — and make sure each hop is its own service, which is what lets Traya infer the dependency edge."
        />
      ) : (
        <Card className="overflow-hidden">
          <Table>
            <thead>
              <tr>
                <Th>Root</Th>
                <Th className="w-[150px]">Trace</Th>
                <Th className="w-[100px]">Duration</Th>
                <Th className="w-[90px]">Spans</Th>
                <Th className="w-[100px]">Services</Th>
                <Th className="w-[110px]">Started</Th>
              </tr>
            </thead>
            <tbody>
              {rows.map((trace) => (
                <Tr key={trace.trace_id}>
                  <Td>
                    <Link
                      to={`/traces/${trace.trace_id}`}
                      className="flex min-w-0 items-center gap-2"
                    >
                      <span className="font-medium text-ink">{trace.root_service}</span>
                      <span className="truncate font-mono text-[12px] text-ink-2">
                        {trace.root_name}
                      </span>
                      {trace.errors > 0 && (
                        <span className="shrink-0 text-[12px] font-medium text-crit">
                          {trace.errors} error{trace.errors > 1 ? "s" : ""}
                        </span>
                      )}
                    </Link>
                  </Td>
                  <Td className="font-mono text-[12px] text-ink-3">
                    {trace.trace_id.slice(0, 12)}…
                  </Td>
                  <Td className="tnum text-[13px] text-ink">{trace.duration_ms}ms</Td>
                  <Td className="tnum text-[13px] text-ink-2">{trace.spans}</Td>
                  <Td className="tnum text-[13px] text-ink-2">{trace.services}</Td>
                  <Td className="tnum text-[13px] text-ink-3">{shortTime(trace.start)}</Td>
                </Tr>
              ))}
            </tbody>
          </Table>
        </Card>
      )}
    </div>
  );
}

function TraceDetail({ traceId }: { traceId: string }) {
  const [spans, setSpans] = useState<Span[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setSpans(null);
    api
      .trace(traceId)
      .then((r) => setSpans(r.spans))
      .catch((e) => setError(String(e)));
  }, [traceId]);

  const total = spans?.length
    ? Math.max(...spans.map((s) => s.start_millis + s.duration_ms)) -
      Math.min(...spans.map((s) => s.start_millis))
    : 0;

  return (
    <div className="rise">
      <PageHeader
        eyebrow={
          <Link to="/traces" className="inline-flex items-center gap-1.5 hover:text-ink">
            <ArrowLeft size={13} /> Traces
          </Link>
        }
        title={<span className="font-mono text-[19px]">{traceId}</span>}
        description={
          spans === null
            ? undefined
            : `${spans.length} spans across ${new Set(spans.map((s) => s.service)).size} services, ${total}ms end to end.`
        }
      />

      {error ? (
        <ErrorState>{error}</ErrorState>
      ) : spans === null ? (
        <CardSkeleton height={280} />
      ) : spans.length === 0 ? (
        <EmptyState
          icon={<Waypoints size={20} />}
          title="No spans for this trace"
          description="The trace may have aged past the telemetry retention window, or its spans were never ingested."
        />
      ) : (
        <Card className="overflow-hidden py-1">
          <TraceWaterfall spans={spans} />
        </Card>
      )}
    </div>
  );
}
