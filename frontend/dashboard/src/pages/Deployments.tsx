import { useMemo, useState } from "react";
import { GitCommitHorizontal } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, type ChangeEvent } from "../api";
import {
  Card,
  DataTable,
  EmptyState,
  ErrorState,
  PageHeader,
  SearchField,
  Segmented,
  TableSkeleton,
  Tag,
} from "../components/ui";
import { relativeTime, shortTime } from "../lib/format";

type Filter = "all" | "deploy" | "config" | "infra" | "flag";

const FILTERS: { value: Filter; label: string }[] = [
  { value: "all", label: "All" },
  { value: "deploy", label: "Deploys" },
  { value: "config", label: "Config" },
  { value: "infra", label: "Infra" },
  { value: "flag", label: "Flags" },
];

const TONE: Record<string, "deploy" | "infra" | "telemetry" | "neutral"> = {
  deploy: "deploy",
  infra: "infra",
  config: "telemetry",
};

const columns: ColumnDef<ChangeEvent>[] = [
  {
    id: "icon",
    header: "",
    size: 44,
    enableSorting: false,
    enableHiding: false,
    cell: () => <GitCommitHorizontal size={14} className="text-deploy" />,
  },
  {
    id: "service",
    accessorKey: "service",
    header: "Service",
    enableHiding: false,
    cell: ({ row }) => <span className="font-medium text-ink">{row.original.service}</span>,
  },
  {
    id: "type",
    accessorKey: "type",
    header: "Type",
    size: 110,
    cell: ({ row }) => <Tag tone={TONE[row.original.type] ?? "neutral"}>{row.original.type}</Tag>,
  },
  {
    id: "version",
    accessorFn: (c) => c.version ?? "",
    header: "Version",
    size: 140,
    cell: ({ row }) => (
      <span className="font-mono text-[12.5px] text-ink-2">{row.original.version ?? "—"}</span>
    ),
  },
  {
    id: "occurred",
    accessorKey: "occurred_at",
    header: "Occurred",
    size: 130,
    cell: ({ row }) => (
      <span className="tnum text-[13px] text-ink-2">{shortTime(row.original.occurred_at)}</span>
    ),
  },
  {
    id: "age",
    accessorKey: "occurred_at",
    header: "Age",
    size: 80,
    cell: ({ row }) => (
      <span className="tnum text-[13px] text-ink-3">{relativeTime(row.original.occurred_at)}</span>
    ),
  },
];

/**
 * The change log every incident is correlated against. Ordered newest first,
 * because the question this page answers is "what changed just before now".
 */
export default function Deployments() {
  const [filter, setFilter] = useState<Filter>("all");
  const [query, setQuery] = useState("");

  const {
    data: changes,
    error,
    isPending,
  } = useQuery({
    queryKey: ["changes", filter],
    queryFn: () => api.changes(100, filter === "all" ? undefined : filter).then((r) => r.data),
  });

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    if (!term) return changes ?? [];
    return (changes ?? []).filter((c) =>
      [c.service, c.type, c.version ?? ""].some((f) => f.toLowerCase().includes(term)),
    );
  }, [changes, query]);

  if (error) return <ErrorState>{String(error)}</ErrorState>;

  return (
    <div>
      <PageHeader
        title="Deployments"
        description="Every change event Traya has ingested. Deploys, config edits, feature flags and infrastructure events are all first-class correlation inputs — a change close to an incident's onset is a candidate cause."
        actions={
          <SearchField
            value={query}
            onChange={setQuery}
            placeholder="Filter service or version"
            className="w-64"
          />
        }
      />

      <div className="mb-4">
        <Segmented options={FILTERS} value={filter} onChange={setFilter} ariaLabel="Change type" />
      </div>

      {isPending ? (
        <TableSkeleton rows={6} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<GitCommitHorizontal size={20} className="text-deploy" />}
          title={query ? `Nothing matching “${query}”` : "No change events recorded"}
          description="Post to /api/v1/events from CI after every release. Traya weighs each change as a candidate cause whenever an incident opens nearby in time."
        />
      ) : (
        <Card className="overflow-hidden">
          <DataTable
            data={rows}
            columns={columns}
            caption="Ingested change events"
            rowLabel={(c) => `${c.type} on ${c.service}`}
            initialSorting={[{ id: "occurred", desc: true }]}
            pageSize={25}
          />
        </Card>
      )}
    </div>
  );
}
