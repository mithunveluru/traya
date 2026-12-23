import { useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { Server } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, type ServiceInfo } from "../api";
import { qk } from "../lib/queryClient";
import {
  Card,
  EmptyState,
  ErrorState,
  HealthDot,
  PageHeader,
  SearchField,
  TableSkeleton,
} from "../components/ui";
import { DataTable } from "../components/ui/data-table";
import { Meter } from "../components/ui/meter";

const columns: ColumnDef<ServiceInfo>[] = [
  {
    id: "dot",
    header: "",
    enableSorting: false,
    enableHiding: false,
    size: 46,
    cell: ({ row }) => <HealthDot health={row.original.health} />,
  },
  {
    id: "name",
    accessorKey: "name",
    header: "Service",
    enableHiding: false,
    cell: ({ row }) => <span className="font-medium text-ink">{row.original.name}</span>,
  },
  {
    id: "status",
    accessorKey: "status",
    header: "Status",
    size: 130,
    cell: ({ row }) => (
      <span className="text-[13px] capitalize text-ink-2">{row.original.status}</span>
    ),
  },
  {
    id: "health",
    // null health sorts as fully healthy so unknowns don't crowd the top
    accessorFn: (s) => s.health ?? 1,
    header: "Health",
    size: 110,
    cell: ({ row }) => (
      <div className="flex items-center gap-2">
        <Meter value={row.original.health} label={`${row.original.name} health`} tone="health" />
        <span className="text-[13px] text-ink-2 tnum">
          {row.original.health == null ? "—" : `${(row.original.health * 100).toFixed(0)}%`}
        </span>
      </div>
    ),
  },
  {
    id: "open",
    accessorFn: (s) => s.open_incidents.length,
    header: "Open incidents",
    size: 150,
    cell: ({ row }) =>
      row.original.open_incidents.length === 0 ? (
        <span className="text-[13px] text-ink-3">None</span>
      ) : (
        <Link
          to={`/incidents/${row.original.open_incidents[0]}`}
          className="text-[13px] font-medium text-crit hover:underline"
        >
          {row.original.open_incidents.length} open
        </Link>
      ),
  },
];

/** Every discovered service and its rolling health, worst first. */
export default function Services() {
  const [query, setQuery] = useState("");

  const {
    data: services,
    error,
    isPending,
  } = useQuery({
    queryKey: qk.services,
    queryFn: () => api.services().then((r) => r.data),
  });

  // filtering stays here; ordering is the table's job now
  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    return (services ?? []).filter((s) => (term ? s.name.toLowerCase().includes(term) : true));
  }, [services, query]);

  if (error) return <ErrorState>{String(error)}</ErrorState>;

  return (
    <div>
      <PageHeader
        title="Services"
        description="Discovered automatically from telemetry. Health is derived from the error rate and latency of every call into a service."
        actions={
          <SearchField
            value={query}
            onChange={setQuery}
            placeholder="Filter services"
            className="w-60"
          />
        }
      />

      {isPending ? (
        <TableSkeleton rows={5} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<Server size={20} />}
          title={query ? `No service named “${query}”` : "No services yet"}
          description="A service appears here the first time it sends telemetry through the gateway — no manual registration required."
        />
      ) : (
        <Card className="overflow-hidden">
          <DataTable
            data={rows}
            columns={columns}
            caption="Discovered services and their rolling health"
            rowLabel={(s) => s.name}
            initialSorting={[{ id: "health", desc: false }]}
          />
        </Card>
      )}
    </div>
  );
}
