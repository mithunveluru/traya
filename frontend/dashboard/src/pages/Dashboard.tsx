import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { CheckCircle2, GitCommitHorizontal, Server } from "lucide-react";
import { api, type ChangeEvent, type IncidentSummary, type ServiceInfo } from "../api";
import {
  Card,
  CardSkeleton,
  EmptyState,
  ErrorState,
  HealthDot,
  PageHeader,
  Section,
  Tag,
} from "../components/ui";
import IncidentCard from "../components/IncidentCard";
import { relativeTime } from "../lib/format";
import { useIncidentStream } from "../ws";

/**
 * Triage. Purposeful sections, not a KPI grid: what is broken (and why),
 * which services are unhealthy, and what changed recently — in that order,
 * because that is the order an engineer asks the questions.
 */
export default function Dashboard() {
  const [incidents, setIncidents] = useState<IncidentSummary[] | null>(null);
  const [services, setServices] = useState<ServiceInfo[] | null>(null);
  const [changes, setChanges] = useState<ChangeEvent[]>([]);
  const [changesFailed, setChangesFailed] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const { tick } = useIncidentStream();

  useEffect(() => {
    Promise.all([api.incidents(), api.services()])
      .then(([i, s]) => {
        setIncidents(i.data);
        setServices(s.data);
        setError(null);
      })
      .catch((e) => setError(String(e)));
    api
      .changes(6)
      .then((c) => {
        setChanges(c.data);
        setChangesFailed(false);
      })
      // a failed fetch is not "no deployments recorded"
      .catch(() => setChangesFailed(true));
  }, [tick]);

  if (error) return <ErrorState>{error}</ErrorState>;

  const open = (incidents ?? []).filter((i) => i.status !== "resolved");
  const unhealthy = (services ?? []).filter((s) => s.health != null && s.health < 0.9);
  const loading = incidents === null || services === null;

  const summary = loading
    ? "Loading system state…"
    : open.length === 0 && unhealthy.length === 0
      ? "All services healthy — no open incidents."
      : [
          open.length > 0 && `${open.length} open incident${open.length > 1 ? "s" : ""}`,
          unhealthy.length > 0 &&
            `${unhealthy.length} service${unhealthy.length > 1 ? "s" : ""} degraded`,
        ]
          .filter(Boolean)
          .join(" · ");

  return (
    <div className="rise">
      <PageHeader title="Overview" description={summary} />

      <Section title="Active incidents" hint={open.length > 0 ? `${open.length}` : undefined}>
        {loading ? (
          <div className="grid gap-4 lg:grid-cols-2">
            <CardSkeleton height={230} />
            <CardSkeleton height={230} />
          </div>
        ) : open.length === 0 ? (
          <EmptyState
            icon={<CheckCircle2 size={20} className="text-ok" />}
            title="Nothing is broken"
            description="Traya is watching your services and will open an incident the moment a signal deviates from its baseline. Resolved incidents stay searchable in the Incidents view."
            action={
              <Link to="/incidents" className="text-[13px] font-medium text-brand hover:underline">
                Browse incident history →
              </Link>
            }
          />
        ) : (
          <div className="grid gap-4 lg:grid-cols-2">
            {open.map((incident) => (
              <IncidentCard key={incident.id} incident={incident} />
            ))}
          </div>
        )}
      </Section>

      <div className="grid gap-6 lg:grid-cols-[1.15fr_1fr]">
        <Section
          title="Service health"
          actions={
            <Link to="/services" className="text-[13px] text-brand hover:underline">
              All services
            </Link>
          }
        >
          {loading ? (
            <CardSkeleton height={180} />
          ) : services!.length === 0 ? (
            <EmptyState
              icon={<Server size={20} />}
              title="No services discovered yet"
              description="Services register themselves the first time they send telemetry through the gateway. Point an OpenTelemetry exporter at it to populate this view."
            />
          ) : (
            <Card className="divide-y divide-hairline">
              {services!.slice(0, 7).map((service) => (
                <div key={service.id} className="flex items-center gap-3 px-4 py-2.5">
                  <HealthDot health={service.health} />
                  <span className="text-[13px] font-medium text-ink">{service.name}</span>
                  <span className="text-[12px] capitalize text-ink-3">{service.status}</span>
                  <span className="ml-auto text-[12px] text-ink-2 tnum">
                    {service.health == null ? "—" : `${(service.health * 100).toFixed(0)}%`}
                  </span>
                  {service.open_incidents.length > 0 && (
                    <Link
                      to={`/incidents/${service.open_incidents[0]}`}
                      className="text-[12px] font-medium text-crit hover:underline"
                    >
                      {service.open_incidents.length} open
                    </Link>
                  )}
                </div>
              ))}
            </Card>
          )}
        </Section>

        <Section title="Recent changes" hint="correlated against every incident">
          {changesFailed ? (
            <ErrorState>Couldn’t load recent changes.</ErrorState>
          ) : loading ? (
            <CardSkeleton height={180} />
          ) : changes.length === 0 ? (
            <EmptyState
              icon={<GitCommitHorizontal size={20} className="text-deploy" />}
              title="No deployments recorded"
              description="Post deploys to /api/v1/events from CI and Traya will weigh them as candidate causes whenever an incident opens nearby in time."
            />
          ) : (
            <Card accent="deploy" className="divide-y divide-hairline">
              {changes.map((change) => (
                <div key={change.id} className="flex items-center gap-3 px-4 py-2.5">
                  <GitCommitHorizontal size={14} className="shrink-0 text-deploy" />
                  <span className="text-[13px] font-medium text-ink">{change.service}</span>
                  {change.version && <Tag tone="deploy">{change.version}</Tag>}
                  <span className="ml-auto text-[12px] text-ink-3 tnum">
                    {relativeTime(change.occurred_at)} ago
                  </span>
                </div>
              ))}
            </Card>
          )}
        </Section>
      </div>
    </div>
  );
}
