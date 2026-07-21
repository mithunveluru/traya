import { useEffect, useMemo, useState } from "react";
import { GitCommitHorizontal } from "lucide-react";
import { api, type ChangeEvent } from "../api";
import {
  Card,
  EmptyState,
  ErrorState,
  PageHeader,
  SearchField,
  Segmented,
  Table,
  TableSkeleton,
  Td,
  Th,
  Tr,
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

/**
 * The change log every incident is correlated against. Ordered newest first,
 * because the question this page answers is "what changed just before now".
 */
export default function Deployments() {
  const [changes, setChanges] = useState<ChangeEvent[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>("all");
  const [query, setQuery] = useState("");

  useEffect(() => {
    setChanges(null);
    setError(null);
    api
      .changes(100, filter === "all" ? undefined : filter)
      .then((r) => setChanges(r.data))
      .catch((e) => setError(String(e)));
  }, [filter]);

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    if (!term) return changes ?? [];
    return (changes ?? []).filter((c) =>
      [c.service, c.type, c.version ?? ""].some((f) => f.toLowerCase().includes(term)),
    );
  }, [changes, query]);

  if (error) return <ErrorState>{error}</ErrorState>;

  return (
    <div className="rise">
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
        <Segmented options={FILTERS} value={filter} onChange={setFilter} />
      </div>

      {changes === null ? (
        <TableSkeleton rows={6} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<GitCommitHorizontal size={20} className="text-deploy" />}
          title={query ? `Nothing matching “${query}”` : "No change events recorded"}
          description="Post to /api/v1/events from CI after every release. Traya weighs each change as a candidate cause whenever an incident opens nearby in time."
        />
      ) : (
        <Card className="overflow-hidden">
          <Table>
            <thead>
              <tr>
                <Th className="w-[44px]" />
                <Th>Service</Th>
                <Th className="w-[110px]">Type</Th>
                <Th className="w-[140px]">Version</Th>
                <Th className="w-[130px]">Occurred</Th>
                <Th className="w-[80px]">Age</Th>
              </tr>
            </thead>
            <tbody>
              {rows.map((change) => (
                <Tr key={change.id}>
                  <Td className="pr-0">
                    <GitCommitHorizontal size={14} className="text-deploy" />
                  </Td>
                  <Td className="font-medium text-ink">{change.service}</Td>
                  <Td>
                    <Tag tone={TONE[change.type] ?? "neutral"}>{change.type}</Tag>
                  </Td>
                  <Td className="font-mono text-[12.5px] text-ink-2">{change.version ?? "—"}</Td>
                  <Td className="tnum text-[13px] text-ink-2">{shortTime(change.occurred_at)}</Td>
                  <Td className="tnum text-[13px] text-ink-3">
                    {relativeTime(change.occurred_at)}
                  </Td>
                </Tr>
              ))}
            </tbody>
          </Table>
        </Card>
      )}
    </div>
  );
}
