import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { ArrowLeft, Waypoints } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, type TraceSummary } from "../api";
import {
  Card,
  CardSkeleton,
  DataTable,
  EmptyState,
  ErrorState,
  PageHeader,
  TableSkeleton,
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

const traceColumns: ColumnDef<TraceSummary>[] = [
  {
    id: "root",
    accessorFn: (t) => `${t.root_service} ${t.root_name}`,
    header: "Root",
    enableHiding: false,
    cell: ({ row }) => (
      <div className="flex min-w-0 items-center gap-2">
        <span className="font-medium text-ink">{row.original.root_service}</span>
        <span className="truncate font-mono text-[12px] text-ink-2">{row.original.root_name}</span>
        {row.original.errors > 0 && (
          <span className="shrink-0 text-[12px] font-medium text-crit">
            {row.original.errors} error{row.original.errors > 1 ? "s" : ""}
          </span>
        )}
      </div>
    ),
  },
  {
    id: "trace",
    accessorKey: "trace_id",
    header: "Trace",
    size: 150,
    enableSorting: false,
    cell: ({ row }) => (
      <span className="font-mono text-[12px] text-ink-3">
        {row.original.trace_id.slice(0, 12)}…
      </span>
    ),
  },
  {
    id: "duration",
    accessorKey: "duration_ms",
    header: "Duration",
    size: 100,
    cell: ({ row }) => (
      <span className="tnum text-[13px] text-ink">{row.original.duration_ms}ms</span>
    ),
  },
  {
    id: "spans",
    accessorKey: "spans",
    header: "Spans",
    size: 90,
    cell: ({ row }) => <span className="tnum text-[13px] text-ink-2">{row.original.spans}</span>,
  },
  {
    id: "services",
    accessorKey: "services",
    header: "Services",
    size: 100,
    cell: ({ row }) => <span className="tnum text-[13px] text-ink-2">{row.original.services}</span>,
  },
  {
    id: "started",
    accessorKey: "start",
    header: "Started",
    size: 110,
    cell: ({ row }) => (
      <span className="tnum text-[13px] text-ink-3">{shortTime(row.original.start)}</span>
    ),
  },
];

/** Trace search, or one trace's span waterfall when a trace ID is routed. */
export default function Traces() {
  const { traceId } = useParams();
  return traceId ? <TraceDetail traceId={traceId} /> : <TraceSearch />;
}

function TraceSearch() {
  const navigate = useNavigate();
  const [service, setService] = useState("");
  const [status, setStatus] = useState("");
  const [minDuration, setMinDuration] = useState("");
  const [range, setRange] = useState("1h");

  const {
    data: rows,
    error,
    isPending,
  } = useQuery({
    queryKey: ["traces", service, status, minDuration, range],
    queryFn: () =>
      api
        .traces({
          service,
          status,
          min_duration_ms: minDuration ? Number(minDuration) : undefined,
          ...rangeWindow(range),
        })
        .then((r) => r.data),
  });

  return (
    <div>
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
        <ErrorState>{String(error)}</ErrorState>
      ) : isPending ? (
        <TableSkeleton rows={6} cols={5} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<Waypoints size={20} />}
          title="No traces in this window"
          description="Traces arrive over OTLP. Widen the range or relax the filters — and make sure each hop is its own service, which is what lets Traya infer the dependency edge."
        />
      ) : (
        <Card className="overflow-hidden">
          <DataTable
            data={rows}
            columns={traceColumns}
            caption="Request traces matching the current filters"
            rowLabel={(t) => `${t.root_service} ${t.root_name}`}
            onRowClick={(t) => navigate(`/traces/${t.trace_id}`)}
            initialSorting={[{ id: "duration", desc: true }]}
            pageSize={25}
          />
        </Card>
      )}
    </div>
  );
}

function TraceDetail({ traceId }: { traceId: string }) {
  const { data: spans, error } = useQuery({
    queryKey: ["trace", traceId],
    queryFn: () => api.trace(traceId).then((r) => r.spans),
  });

  const total = spans?.length
    ? Math.max(...spans.map((s) => s.start_millis + s.duration_ms)) -
      Math.min(...spans.map((s) => s.start_millis))
    : 0;

  return (
    <div>
      <PageHeader
        eyebrow={
          <Link to="/traces" className="inline-flex items-center gap-1.5 hover:text-ink">
            <ArrowLeft size={13} /> Traces
          </Link>
        }
        title={<span className="font-mono text-[19px]">{traceId}</span>}
        description={
          !spans
            ? undefined
            : `${spans.length} spans across ${new Set(spans.map((s) => s.service)).size} services, ${total}ms end to end.`
        }
      />

      {error ? (
        <ErrorState>{String(error)}</ErrorState>
      ) : !spans ? (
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
