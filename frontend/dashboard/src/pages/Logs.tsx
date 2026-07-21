import { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { ScrollText } from "lucide-react";
import { api, type LogEntry } from "../api";
import {
  Card,
  EmptyState,
  ErrorState,
  PageHeader,
  SearchField,
  TableSkeleton,
} from "../components/ui";
import { RangeSelect, Select, ServiceSelect, rangeWindow } from "../components/explore/Filters";
import { shortTime } from "../lib/format";

const SEVERITIES = [
  { value: "", label: "All levels" },
  { value: "ERROR", label: "Error" },
  { value: "WARN", label: "Warn" },
  { value: "INFO", label: "Info" },
  { value: "DEBUG", label: "Debug" },
];

function toneFor(severity: string): string {
  const level = severity.toUpperCase();
  if (level.startsWith("ERROR") || level.startsWith("FATAL")) return "text-crit";
  if (level.startsWith("WARN")) return "text-warn";
  return "text-ink-3";
}

/** Free-text search over log bodies in a window, newest first. */
export default function Logs() {
  const [rows, setRows] = useState<LogEntry[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [service, setService] = useState("");
  const [severity, setSeverity] = useState("");
  const [range, setRange] = useState("1h");
  const [query, setQuery] = useState("");
  // committed separately so every keystroke is not a ClickHouse scan
  const [term, setTerm] = useState("");

  useEffect(() => {
    const id = setTimeout(() => setTerm(query), 300);
    return () => clearTimeout(id);
  }, [query]);

  const load = useCallback(() => {
    setRows(null);
    setError(null);
    api
      .logs({ service, severity, q: term, ...rangeWindow(range), limit: 200 })
      .then((r) => setRows(r.data))
      .catch((e) => setError(String(e)));
  }, [service, severity, range, term]);

  useEffect(load, [load]);

  return (
    <div className="rise">
      <PageHeader
        title="Logs"
        description="Raw log search across the telemetry store. Entries carrying a trace ID link straight to the trace they belong to, which is the join an incident investigation usually needs."
        actions={
          <SearchField
            value={query}
            onChange={setQuery}
            placeholder="Search log body"
            className="w-64"
          />
        }
      />

      <div className="mb-4 flex flex-wrap items-center gap-2">
        <ServiceSelect value={service} onChange={setService} />
        <Select
          ariaLabel="Severity"
          value={severity}
          onChange={setSeverity}
          options={SEVERITIES}
          className="w-32"
        />
        <RangeSelect value={range} onChange={setRange} />
      </div>

      {error ? (
        <ErrorState>{error}</ErrorState>
      ) : rows === null ? (
        <TableSkeleton rows={8} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<ScrollText size={20} />}
          title="No logs in this window"
          description="Widen the time range, clear the filters, or check that the service is exporting logs over OTLP to the gateway."
        />
      ) : (
        <Card className="overflow-hidden">
          <div className="divide-y divide-hairline font-mono text-[12.5px]">
            {rows.map((entry, index) => (
              <div
                key={`${entry.ts}-${index}`}
                className="flex items-start gap-3 px-4 py-2 hover:bg-sunken/60"
              >
                <span className="tnum shrink-0 text-ink-3">{shortTime(entry.ts)}</span>
                <span className={`w-12 shrink-0 font-medium ${toneFor(entry.severity)}`}>
                  {entry.severity || "—"}
                </span>
                <span className="w-32 shrink-0 truncate text-ink-2" title={entry.service}>
                  {entry.service}
                </span>
                <span className="min-w-0 flex-1 whitespace-pre-wrap break-words text-ink">
                  {entry.body}
                </span>
                {entry.trace_id && (
                  <Link
                    to={`/traces/${entry.trace_id}`}
                    className="shrink-0 text-brand hover:underline"
                    title={entry.trace_id}
                  >
                    trace
                  </Link>
                )}
              </div>
            ))}
          </div>
        </Card>
      )}
    </div>
  );
}
