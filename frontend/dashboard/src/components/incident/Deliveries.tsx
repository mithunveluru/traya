import { useQuery } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, type Delivery } from "../../api";
import { Card, DataTable, ErrorState } from "../ui";
import { shortTime } from "../../lib/format";

const TONE: Record<Delivery["status"], string> = {
  delivered: "text-ok",
  pending: "text-warn",
  dead: "text-crit",
};

const columns: ColumnDef<Delivery>[] = [
  {
    id: "kind",
    accessorKey: "kind",
    header: "Event",
    enableHiding: false,
    cell: ({ row }) => <span className="font-medium text-ink">{row.original.kind}</span>,
  },
  {
    id: "status",
    accessorKey: "status",
    header: "Status",
    cell: ({ row }) => <span className={TONE[row.original.status]}>{row.original.status}</span>,
  },
  {
    id: "attempts",
    accessorKey: "attempts",
    header: "Attempts",
    size: 90,
    cell: ({ row }) => <span className="tnum text-ink-2">{row.original.attempts}</span>,
  },
  {
    id: "when",
    accessorFn: (d) => d.delivered_at ?? d.created_at,
    header: "When",
    size: 110,
    cell: ({ row }) => (
      <span
        className="tnum text-ink-2"
        title={row.original.delivered_at ?? row.original.created_at}
      >
        {row.original.delivered_at
          ? shortTime(row.original.delivered_at)
          : row.original.status === "pending"
            ? `retry ${shortTime(row.original.next_attempt_at)}`
            : shortTime(row.original.created_at)}
      </span>
    ),
  },
  {
    id: "error",
    accessorFn: (d) => d.last_error ?? "",
    header: "Last error",
    enableSorting: false,
    cell: ({ row }) => (
      <span className="font-mono text-[12px] text-ink-3">{row.original.last_error ?? "—"}</span>
    ),
  },
];

/**
 * Was anyone actually told? The delivery ledger answers that with attempts and
 * the last error, so a silent endpoint is visible rather than assumed.
 */
export default function Deliveries({ incidentId }: { incidentId: string }) {
  const {
    data: deliveries,
    error: failed,
    isPending,
  } = useQuery({
    queryKey: ["deliveries", incidentId],
    queryFn: () => api.deliveries(incidentId).then((r) => r.data),
  });

  if (failed) return <ErrorState>Couldn’t load the delivery ledger.</ErrorState>;
  if (isPending || !deliveries) return <Card className="p-5 text-[13px] text-ink-3">Loading…</Card>;

  if (deliveries.length === 0) {
    return (
      <Card className="p-5 text-[13px] text-ink-2">
        Nothing was sent for this incident. Either no webhook is configured, or a maintenance window
        silenced it — detection and analysis run either way.
      </Card>
    );
  }

  return (
    <Card className="overflow-hidden">
      <DataTable
        data={deliveries}
        columns={columns}
        caption="Notification delivery attempts for this incident"
      />
    </Card>
  );
}
