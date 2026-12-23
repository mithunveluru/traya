import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { api, tokenStore, type DetectionRule } from "../api";
import {
  Button,
  Card,
  CardSkeleton,
  DataTable,
  ErrorState,
  PageHeader,
  Section,
} from "../components/ui";
import { clearPrefs, useFavourites, useRecents } from "../lib/prefs";
import { readClaims } from "../lib/session";
import NotificationSettings from "../components/NotificationSettings";

const ruleColumns: ColumnDef<DetectionRule>[] = [
  {
    id: "name",
    accessorKey: "name",
    header: "Detection rule",
    enableHiding: false,
    cell: ({ row }) => <span className="font-medium text-ink">{row.original.name}</span>,
  },
  {
    id: "metric",
    accessorKey: "metric",
    header: "Metric",
    cell: ({ row }) => (
      <span className="font-mono text-[12.5px] text-ink-2">{row.original.metric}</span>
    ),
  },
  {
    id: "z",
    accessorKey: "z",
    header: "z",
    size: 80,
    cell: ({ row }) => <span className="tnum text-ink-2">{row.original.z}</span>,
  },
  {
    id: "sustain",
    accessorKey: "for_seconds",
    header: "Sustain",
    size: 100,
    cell: ({ row }) => <span className="tnum text-ink-2">{row.original.for_seconds}s</span>,
  },
];

function Row({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div className="flex items-center justify-between gap-4 px-5 py-3.5">
      <span className="text-[13px] text-ink-2">{label}</span>
      <span className="min-w-0 text-right text-[13px] text-ink">{children}</span>
    </div>
  );
}

export default function Settings() {
  const [collapsed, setCollapsed] = useState(
    () => localStorage.getItem("traya_sidebar") === "collapsed",
  );
  const recents = useRecents();
  const { ids } = useFavourites();

  const { data: engine, error } = useQuery({
    queryKey: ["settings"],
    queryFn: () => api.settings(),
  });

  const claims = readClaims(tokenStore.get());

  return (
    <div>
      <PageHeader
        title="Settings"
        description="Your session and local preferences, plus the live analysis configuration. Weights and rules are owned by the intelligence tier and shown here read-only, so what you see is what produced your last RCA."
      />

      <Section title="Session">
        <Card className="divide-y divide-hairline">
          <Row label="Tenant">
            <span className="font-mono">{claims.tenant ?? "—"}</span>
          </Row>
          <Row label="Role">
            <span className="capitalize">{claims.role ?? "—"}</span>
          </Row>
          <Row label="Token expires">
            {claims.exp
              ? new Date(claims.exp * 1000).toISOString().replace("T", " ").slice(0, 19)
              : "—"}
          </Row>
          <Row label="Sign out">
            <Button
              size="sm"
              variant="danger"
              onClick={() => {
                tokenStore.clear();
                window.location.reload();
              }}
            >
              Sign out
            </Button>
          </Row>
        </Card>
      </Section>

      <Section title="Preferences" hint="stored in this browser only">
        <Card className="divide-y divide-hairline">
          <Row label="Sidebar starts collapsed">
            <input
              type="checkbox"
              aria-label="Sidebar starts collapsed"
              checked={collapsed}
              onChange={(e) => {
                setCollapsed(e.target.checked);
                localStorage.setItem("traya_sidebar", e.target.checked ? "collapsed" : "expanded");
              }}
              className="h-4 w-4 accent-[var(--color-brand)]"
            />
          </Row>
          <Row label="Pinned and recent incidents">
            <span className="flex items-center gap-3">
              <span className="text-ink-3">
                {ids.length} pinned, {recents.length} recent
              </span>
              <Button size="sm" onClick={clearPrefs} disabled={ids.length + recents.length === 0}>
                Clear
              </Button>
            </span>
          </Row>
        </Card>
      </Section>

      <NotificationSettings />

      <Section title="Analysis engine" hint="read-only">
        {error ? (
          <ErrorState>{String(error)}</ErrorState>
        ) : !engine ? (
          <CardSkeleton height={200} />
        ) : (
          <div className="flex flex-col gap-4">
            <Card className="divide-y divide-hairline">
              <Row label="Engine version">
                <span className="font-mono">{engine.engine_version}</span>
              </Row>
              <Row label="Scoring weights">
                <span className="tnum font-mono text-[12.5px]">
                  temporal {engine.weights.temporal} · topological {engine.weights.topological} ·
                  strength {engine.weights.strength} · directionality{" "}
                  {engine.weights.directionality}
                </span>
              </Row>
            </Card>

            <Card className="overflow-hidden">
              <DataTable
                data={engine.rules}
                columns={ruleColumns}
                caption="Detection rules the engine evaluates"
              />
            </Card>
          </div>
        )}
      </Section>
    </div>
  );
}
