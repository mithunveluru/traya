import { useEffect, useState } from "react";
import { api, tokenStore, type Settings as EngineSettings } from "../api";
import {
  Button,
  Card,
  CardSkeleton,
  ErrorState,
  PageHeader,
  Section,
  Table,
  Td,
  Th,
  Tr,
} from "../components/ui";
import { clearPrefs, useFavourites, useRecents } from "../lib/prefs";

/** Claims are display-only here; the server derives tenant and role itself. */
function readClaims(token: string | null): { tenant?: string; role?: string; exp?: number } {
  if (!token) return {};
  try {
    const [, payload] = token.split(".");
    return JSON.parse(atob(payload.replace(/-/g, "+").replace(/_/g, "/")));
  } catch {
    return {};
  }
}

function Row({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div className="flex items-center justify-between gap-4 px-5 py-3.5">
      <span className="text-[13px] text-ink-2">{label}</span>
      <span className="min-w-0 text-right text-[13px] text-ink">{children}</span>
    </div>
  );
}

export default function Settings() {
  const [engine, setEngine] = useState<EngineSettings | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [collapsed, setCollapsed] = useState(
    () => localStorage.getItem("traya_sidebar") === "collapsed",
  );
  const recents = useRecents();
  const { ids } = useFavourites();

  useEffect(() => {
    api
      .settings()
      .then(setEngine)
      .catch((e) => setError(String(e)));
  }, []);

  const claims = readClaims(tokenStore.get());

  return (
    <div className="rise">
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

      <Section title="Analysis engine" hint="read-only">
        {error ? (
          <ErrorState>{error}</ErrorState>
        ) : engine === null ? (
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
              <Table>
                <thead>
                  <tr>
                    <Th>Detection rule</Th>
                    <Th>Metric</Th>
                    <Th className="w-[80px]">z</Th>
                    <Th className="w-[100px]">Sustain</Th>
                  </tr>
                </thead>
                <tbody>
                  {engine.rules.map((rule) => (
                    <Tr key={rule.name}>
                      <Td className="font-medium text-ink">{rule.name}</Td>
                      <Td className="font-mono text-[12.5px] text-ink-2">{rule.metric}</Td>
                      <Td className="tnum text-ink-2">{rule.z}</Td>
                      <Td className="tnum text-ink-2">{rule.for_seconds}s</Td>
                    </Tr>
                  ))}
                </tbody>
              </Table>
            </Card>
          </div>
        )}
      </Section>
    </div>
  );
}
