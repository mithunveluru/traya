import { useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { Activity, ChevronLeft, ChevronRight } from "lucide-react";
import { api, type IncidentSummary } from "../api";
import {
  Button,
  Card,
  EmptyState,
  ErrorState,
  PageHeader,
  RoleTag,
  SearchField,
  Segmented,
  Severity,
  Status,
  Table,
  TableSkeleton,
  Td,
  Th,
  Tr,
} from "../components/ui";
import { relativeTime } from "../lib/format";
import { SEVERITY_RANK } from "../lib/theme";
import { useIncidentStream } from "../ws";

type Filter = "open" | "resolved" | "all";
type SortKey = "severity" | "onset" | "title";
const PAGE_SIZE = 12;

/** The full incident history: filter, search, sort, paginate. */
export default function Incidents() {
  const navigate = useNavigate();
  const [incidents, setIncidents] = useState<IncidentSummary[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>("open");
  const [query, setQuery] = useState("");
  const [sort, setSort] = useState<SortKey>("severity");
  const [direction, setDirection] = useState<"asc" | "desc">("desc");
  const [page, setPage] = useState(0);
  const { tick } = useIncidentStream();

  useEffect(() => {
    api
      .incidents()
      .then((r) => {
        setIncidents(r.data);
        setError(null);
      })
      .catch((e) => setError(String(e)));
  }, [tick]);

  useEffect(() => setPage(0), [filter, query, sort, direction]);

  const counts = useMemo(() => {
    const all = incidents ?? [];
    const open = all.filter((i) => i.status !== "resolved").length;
    return { open, resolved: all.length - open, all: all.length };
  }, [incidents]);

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    const sign = direction === "asc" ? 1 : -1;
    return (incidents ?? [])
      .filter((i) =>
        filter === "all"
          ? true
          : filter === "open"
            ? i.status !== "resolved"
            : i.status === "resolved",
      )
      .filter((i) =>
        term === ""
          ? true
          : i.title.toLowerCase().includes(term) ||
            (i.top_hypothesis ?? "").toLowerCase().includes(term) ||
            i.affected_services.some((s) => s.name.toLowerCase().includes(term)),
      )
      .sort((a, b) => {
        if (sort === "title") return sign * a.title.localeCompare(b.title);
        if (sort === "onset") return sign * (a.onset_at ?? "").localeCompare(b.onset_at ?? "");
        return sign * ((SEVERITY_RANK[a.severity] ?? 0) - (SEVERITY_RANK[b.severity] ?? 0));
      });
  }, [incidents, filter, query, sort, direction]);

  const pages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
  const pageRows = rows.slice(page * PAGE_SIZE, page * PAGE_SIZE + PAGE_SIZE);

  const sortBy = (key: SortKey) => {
    if (key === sort) {
      setDirection((d) => (d === "desc" ? "asc" : "desc"));
    } else {
      setSort(key);
      // names read A→Z first; severity and age are most useful worst/newest first
      setDirection(key === "title" ? "asc" : "desc");
    }
  };

  if (error) return <ErrorState>{error}</ErrorState>;

  return (
    <div className="rise">
      <PageHeader
        title="Incidents"
        description="Everything Traya has detected, newest and most severe first."
        actions={
          <div className="flex items-center gap-2">
            <SearchField
              value={query}
              onChange={setQuery}
              placeholder="Search title, service, cause"
              className="w-64"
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
      />

      {incidents === null ? (
        <TableSkeleton rows={6} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<Activity size={20} />}
          title={query ? `No incidents match “${query}”` : "No incidents here"}
          description={
            query
              ? "Try a service name, part of an incident title, or clear the search to see everything."
              : "Traya opens an incident when a signal sustains a deviation from its baseline. Nothing has crossed that bar in this view."
          }
          action={
            query ? (
              <Button onClick={() => setQuery("")}>Clear search</Button>
            ) : (
              <Button onClick={() => setFilter("all")}>Show all incidents</Button>
            )
          }
        />
      ) : (
        <>
          <Card className="overflow-hidden">
            <Table>
              <thead>
                <tr>
                  <Th
                    sortable
                    active={sort === "severity"}
                    direction={direction}
                    onClick={() => sortBy("severity")}
                    className="w-[118px]"
                  >
                    Severity
                  </Th>
                  <Th
                    sortable
                    active={sort === "title"}
                    direction={direction}
                    onClick={() => sortBy("title")}
                  >
                    Incident
                  </Th>
                  <Th className="w-[220px]">Services</Th>
                  <Th>Likely cause</Th>
                  <Th
                    sortable
                    active={sort === "onset"}
                    direction={direction}
                    onClick={() => sortBy("onset")}
                    className="w-[92px]"
                  >
                    Age
                  </Th>
                </tr>
              </thead>
              <tbody>
                {pageRows.map((incident) => (
                  <Tr key={incident.id} onClick={() => navigate(`/incidents/${incident.id}`)}>
                    <Td>
                      <Severity level={incident.severity} dense />
                    </Td>
                    <Td>
                      <div className="font-medium text-ink group-hover:text-brand">
                        {incident.title}
                      </div>
                      <div className="mt-0.5">
                        <Status value={incident.status} />
                      </div>
                    </Td>
                    <Td>
                      <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
                        {incident.affected_services.map((service) => (
                          <span key={service.name} className="flex items-center gap-1 text-[13px]">
                            <span className="text-ink-2">{service.name}</span>
                            <RoleTag role={service.role} />
                          </span>
                        ))}
                      </div>
                    </Td>
                    <Td className="text-[13px] text-ink-2">
                      {incident.top_hypothesis ? (
                        <>
                          <span className="line-clamp-2">{incident.top_hypothesis}</span>
                          {incident.confidence_label && (
                            <span className="text-[12px] text-ink-3">
                              {incident.confidence_label} confidence
                            </span>
                          )}
                        </>
                      ) : (
                        <span className="text-ink-3">Analysing…</span>
                      )}
                    </Td>
                    <Td className="whitespace-nowrap text-[13px] text-ink-3 tnum">
                      {relativeTime(incident.onset_at)}
                    </Td>
                  </Tr>
                ))}
              </tbody>
            </Table>
          </Card>

          {pages > 1 && (
            <div className="mt-4 flex items-center justify-between">
              <span className="text-[13px] text-ink-3 tnum">
                {page * PAGE_SIZE + 1}–{Math.min((page + 1) * PAGE_SIZE, rows.length)} of{" "}
                {rows.length}
              </span>
              <div className="flex items-center gap-2">
                <Button size="sm" disabled={page === 0} onClick={() => setPage((p) => p - 1)}>
                  <ChevronLeft size={14} /> Previous
                </Button>
                <Button
                  size="sm"
                  disabled={page >= pages - 1}
                  onClick={() => setPage((p) => p + 1)}
                >
                  Next <ChevronRight size={14} />
                </Button>
              </div>
            </div>
          )}
        </>
      )}
    </div>
  );
}
