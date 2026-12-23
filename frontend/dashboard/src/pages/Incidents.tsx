import { useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { Activity } from "lucide-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, type IncidentSummary } from "../api";
import {
  Button,
  Card,
  DataTable,
  EmptyState,
  ErrorState,
  PageHeader,
  RoleTag,
  SearchField,
  Segmented,
  Severity,
  Status,
  TableSkeleton,
} from "../components/ui";
import { qk } from "../lib/queryClient";
import { relativeTime } from "../lib/format";
import { SEVERITY_RANK } from "../lib/theme";
import { useIncidentStream } from "../ws";

type Filter = "open" | "resolved" | "all";
const PAGE_SIZE = 12;

const columns: ColumnDef<IncidentSummary>[] = [
  {
    id: "severity",
    // rank, not the label — "critical" must not sort under "low" alphabetically
    accessorFn: (i) => SEVERITY_RANK[i.severity] ?? 0,
    header: "Severity",
    size: 118,
    enableHiding: false,
    cell: ({ row }) => <Severity level={row.original.severity} dense />,
  },
  {
    id: "title",
    accessorKey: "title",
    header: "Incident",
    enableHiding: false,
    cell: ({ row }) => (
      <>
        <div className="font-medium text-ink group-hover:text-brand">{row.original.title}</div>
        <div className="mt-0.5 flex flex-wrap items-center gap-x-2.5 gap-y-1">
          <Status value={row.original.status} />
          {row.original.acknowledged_at ? (
            <span className="text-[12px] text-ink-3">
              acked{row.original.acknowledged_by ? ` · ${row.original.acknowledged_by}` : ""}
            </span>
          ) : (
            row.original.status !== "resolved" && (
              <span className="text-[12px] font-medium text-warn">unacked</span>
            )
          )}
          {row.original.assignee && (
            <span className="text-[12px] text-ink-2">→ {row.original.assignee}</span>
          )}
        </div>
      </>
    ),
  },
  {
    id: "services",
    header: "Services",
    size: 220,
    enableSorting: false,
    cell: ({ row }) => (
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
        {row.original.affected_services.map((service) => (
          <span key={service.name} className="flex items-center gap-1 text-[13px]">
            <span className="text-ink-2">{service.name}</span>
            <RoleTag role={service.role} />
          </span>
        ))}
      </div>
    ),
  },
  {
    id: "cause",
    header: "Likely cause",
    enableSorting: false,
    cell: ({ row }) =>
      row.original.top_hypothesis ? (
        <div className="text-[13px] text-ink-2">
          <span className="line-clamp-2">{row.original.top_hypothesis}</span>
          {row.original.confidence_label && (
            <span className="text-[12px] text-ink-3">
              {row.original.confidence_label} confidence
            </span>
          )}
        </div>
      ) : (
        <span className="text-[13px] text-ink-3">Analysing…</span>
      ),
  },
  {
    id: "onset",
    accessorFn: (i) => i.onset_at ?? "",
    header: "Age",
    size: 92,
    cell: ({ row }) => (
      <span className="tnum whitespace-nowrap text-[13px] text-ink-3">
        {relativeTime(row.original.onset_at)}
      </span>
    ),
  },
];

/** The full incident history: filter, search, sort, paginate. */
export default function Incidents() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [filter, setFilter] = useState<Filter>("open");
  const [query, setQuery] = useState("");
  const { tick } = useIncidentStream();

  const {
    data: incidents,
    error,
    isPending,
  } = useQuery({
    queryKey: qk.incidents,
    queryFn: () => api.incidents().then((r) => r.data),
  });

  useEffect(() => {
    if (tick > 0) queryClient.invalidateQueries({ queryKey: qk.incidents });
  }, [tick, queryClient]);

  const counts = useMemo(() => {
    const all = incidents ?? [];
    const open = all.filter((i) => i.status !== "resolved").length;
    return { open, resolved: all.length - open, all: all.length };
  }, [incidents]);

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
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
      );
  }, [incidents, filter, query]);

  if (error) return <ErrorState>{String(error)}</ErrorState>;

  return (
    <div>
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
              ariaLabel="Incident status"
              options={[
                { value: "open", label: "Open", count: counts.open },
                { value: "resolved", label: "Resolved", count: counts.resolved },
                { value: "all", label: "All", count: counts.all },
              ]}
            />
          </div>
        }
      />

      {isPending ? (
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
        <Card className="overflow-hidden">
          <DataTable
            data={rows}
            columns={columns}
            caption="Detected incidents"
            rowLabel={(i) => i.title}
            onRowClick={(i) => navigate(`/incidents/${i.id}`)}
            initialSorting={[{ id: "severity", desc: true }]}
            pageSize={PAGE_SIZE}
          />
        </Card>
      )}
    </div>
  );
}
