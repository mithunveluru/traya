import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { api, type ChangeEvent, type IncidentSummary, type ServiceInfo } from "../api";
import {
  Empty,
  ErrorNote,
  HealthDot,
  Loading,
  Panel,
  Role,
  SectionTitle,
  Segmented,
  Severity,
  Status,
  Input,
} from "../components/ui";
import { relativeTime } from "../lib/format";
import { SEVERITY_RANK } from "../lib/theme";
import { useIncidentStream } from "../ws";

type Filter = "open" | "resolved" | "all";
type SortKey = "severity" | "onset" | "title";

/**
 * Triage screen. It answers one question — what needs attention — with a
 * scannable table rather than a wall of cards, and keeps resolved incidents a
 * filter away instead of a competing section.
 */
export default function Overview() {
  const [services, setServices] = useState<ServiceInfo[] | null>(null);
  const [incidents, setIncidents] = useState<IncidentSummary[] | null>(null);
  const [changes, setChanges] = useState<ChangeEvent[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>("open");
  const [query, setQuery] = useState("");
  const [sort, setSort] = useState<SortKey>("severity");
  const { tick } = useIncidentStream();

  useEffect(() => {
    Promise.all([api.services(), api.incidents()])
      .then(([s, i]) => {
        setServices(s.data);
        setIncidents(i.data);
        setError(null);
      })
      .catch((e) => setError(String(e)));
    // the change log is context, not the headline: its absence never blocks triage
    api
      .changes()
      .then((c) => setChanges(c.data))
      .catch(() => setChanges([]));
  }, [tick]);

  const counts = useMemo(() => {
    const all = incidents ?? [];
    const open = all.filter((i) => i.status !== "resolved").length;
    return { open, resolved: all.length - open, all: all.length };
  }, [incidents]);

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    return (incidents ?? [])
      .filter((i) =>
        filter === "all" ? true : filter === "open" ? i.status !== "resolved" : i.status === "resolved",
      )
      .filter((i) =>
        term === ""
          ? true
          : i.title.toLowerCase().includes(term) ||
            (i.top_hypothesis ?? "").toLowerCase().includes(term) ||
            i.affected_services.some((s) => s.name.toLowerCase().includes(term)),
      )
      .sort((a, b) => {
        if (sort === "title") return a.title.localeCompare(b.title);
        if (sort === "onset") return (b.onset_at ?? "").localeCompare(a.onset_at ?? "");
        const bySeverity = (SEVERITY_RANK[b.severity] ?? 0) - (SEVERITY_RANK[a.severity] ?? 0);
        return bySeverity !== 0 ? bySeverity : (b.onset_at ?? "").localeCompare(a.onset_at ?? "");
      });
  }, [incidents, filter, query, sort]);

  if (error) return <ErrorNote>{error}</ErrorNote>;
  if (!incidents || !services) return <Loading what="incidents" />;

  const header = (key: SortKey, label: string, className = "") => (
    <th className={`px-3 py-2 text-left font-medium ${className}`}>
      <button
        onClick={() => setSort(key)}
        className={`hover:text-slate-900 ${sort === key ? "text-slate-900" : ""}`}
      >
        {label}
      </button>
    </th>
  );

  return (
    <div className="enter flex flex-col gap-8">
      <section>
        <SectionTitle
          action={
            <div className="flex items-center gap-2">
              <Input
                value={query}
                onChange={setQuery}
                placeholder="Filter incidents"
                ariaLabel="Filter incidents"
                className="w-48"
              />
              <Segmented<Filter>
                value={filter}
                onChange={setFilter}
                options={[
                  { value: "open", label: "Open", count: counts.open },
                  { value: "resolved", label: "Resolved", count: counts.resolved },
                  { value: "all", label: "All", count: counts.all },
                ]}
              />
            </div>
          }
        >
          Incidents
        </SectionTitle>

        {rows.length === 0 ? (
          <Empty>
            {filter === "open" ? "No open incidents." : "Nothing matches this filter."}
          </Empty>
        ) : (
          <Panel className="overflow-hidden">
            <table className="w-full text-sm">
              <thead className="border-b border-slate-200 text-xs text-slate-500">
                <tr>
                  {header("severity", "Severity", "w-24")}
                  {header("title", "Incident")}
                  <th className="px-3 py-2 text-left font-medium">Services</th>
                  <th className="px-3 py-2 text-left font-medium">Likely cause</th>
                  {header("onset", "Onset", "w-24")}
                </tr>
              </thead>
              <tbody>
                {rows.map((incident) => (
                  <tr key={incident.id} className="border-b border-slate-100 last:border-0 hover:bg-slate-50">
                    <td className="px-3 py-2.5 align-top">
                      <Severity level={incident.severity} />
                    </td>
                    <td className="px-3 py-2.5 align-top">
                      <Link
                        to={`/incidents/${incident.id}`}
                        className="font-medium text-slate-900 hover:text-indigo-700 hover:underline"
                      >
                        {incident.title}
                      </Link>
                      <div className="mt-0.5">
                        <Status value={incident.status} />
                      </div>
                    </td>
                    <td className="px-3 py-2.5 align-top">
                      <div className="flex flex-wrap items-center gap-1.5">
                        {incident.affected_services.map((service) => (
                          <span key={service.name} className="flex items-center gap-1">
                            <span className="text-slate-700">{service.name}</span>
                            <Role role={service.role} />
                          </span>
                        ))}
                      </div>
                    </td>
                    <td className="px-3 py-2.5 align-top text-slate-600">
                      {incident.top_hypothesis ? (
                        <>
                          <span className="line-clamp-2">{incident.top_hypothesis}</span>
                          {incident.confidence_label && (
                            <span className="text-xs text-slate-400">
                              {incident.confidence_label} confidence
                            </span>
                          )}
                        </>
                      ) : (
                        <span className="text-slate-400">Analysing…</span>
                      )}
                    </td>
                    <td className="px-3 py-2.5 align-top whitespace-nowrap text-slate-500 tnum">
                      {relativeTime(incident.onset_at)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </Panel>
        )}
      </section>

      {changes.length > 0 && (
        <section>
          <SectionTitle
            action={<span className="text-xs text-slate-400">Correlated against every incident</span>}
          >
            Recent changes
          </SectionTitle>
          <Panel className="overflow-hidden">
            <table className="w-full text-sm">
              <tbody>
                {changes.map((change) => (
                  <tr key={change.id} className="border-b border-slate-100 last:border-0">
                    <td className="w-16 py-2 pl-3 text-slate-500 tnum">
                      {relativeTime(change.occurred_at)}
                    </td>
                    <td className="w-20 py-2 text-slate-500">{change.type}</td>
                    <td className="py-2 font-medium text-slate-900">{change.service}</td>
                    <td className="py-2 pr-3 text-right text-slate-600 tnum">
                      {change.version ?? "—"}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </Panel>
        </section>
      )}

      <section>
        <SectionTitle>Services</SectionTitle>
        {services.length === 0 ? (
          <Empty>No services discovered yet.</Empty>
        ) : (
          <Panel className="overflow-hidden">
            <table className="w-full text-sm">
              <tbody>
                {services.map((service) => (
                  <tr key={service.id} className="border-b border-slate-100 last:border-0 hover:bg-slate-50">
                    <td className="w-6 py-2 pl-3">
                      <HealthDot health={service.health} />
                    </td>
                    <td className="py-2 pr-3 font-medium text-slate-900">{service.name}</td>
                    <td className="py-2 pr-3 capitalize text-slate-500">{service.status}</td>
                    <td className="py-2 pr-3 text-slate-500 tnum">
                      {service.health == null ? "—" : `${(service.health * 100).toFixed(0)}%`}
                    </td>
                    <td className="py-2 pr-3 text-right">
                      {service.open_incidents.length > 0 && (
                        <Link
                          to={`/incidents/${service.open_incidents[0]}`}
                          className="text-red-700 hover:underline"
                        >
                          {service.open_incidents.length} open
                        </Link>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </Panel>
        )}
      </section>
    </div>
  );
}
