import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { api, type IncidentSummary, type ServiceInfo } from "../api";
import { SeverityBadge, StatusDot } from "../components/badges";
import { shortTime } from "../lib/format";
import { useIncidentStream } from "../ws";

/** Triage-first: open incidents dominate, healthy services stay calm. */
export default function Overview() {
  const [services, setServices] = useState<ServiceInfo[]>([]);
  const [incidents, setIncidents] = useState<IncidentSummary[]>([]);
  const [error, setError] = useState<string | null>(null);
  const { tick } = useIncidentStream();

  useEffect(() => {
    Promise.all([api.services(), api.incidents()])
      .then(([servicesResponse, incidentsResponse]) => {
        setServices(servicesResponse.data);
        setIncidents(incidentsResponse.data);
        setError(null);
      })
      .catch((e) => setError(String(e)));
  }, [tick]);

  const open = incidents.filter((incident) => incident.status !== "resolved");
  const recent = incidents.filter((incident) => incident.status === "resolved").slice(0, 5);

  if (error) {
    return <p className="text-sm text-red-400">Cannot reach the API: {error}</p>;
  }
  return (
    <div className="flex flex-col gap-8">
      <section>
        <h2 className="mb-3 text-xs font-semibold uppercase tracking-widest text-neutral-500">
          Open incidents
        </h2>
        {open.length === 0 ? (
          <p className="rounded border border-neutral-800 bg-neutral-900 px-4 py-3 text-sm text-emerald-400">
            All quiet — no open incidents.
          </p>
        ) : (
          <div className="flex flex-col gap-2">
            {open.map((incident) => (
              <Link
                key={incident.id}
                to={`/incidents/${incident.id}`}
                className="rounded border border-red-900/60 bg-red-950/30 px-4 py-3 hover:bg-red-950/60"
              >
                <div className="flex items-center gap-3">
                  <SeverityBadge severity={incident.severity} />
                  <span className="font-medium">{incident.title}</span>
                  <span className="ml-auto text-xs text-neutral-500">
                    onset {shortTime(incident.onset_at)}
                  </span>
                </div>
                {incident.top_hypothesis && (
                  <p className="mt-1 text-sm text-neutral-400">
                    {incident.top_hypothesis} · {incident.confidence_label} ({incident.confidence})
                  </p>
                )}
              </Link>
            ))}
          </div>
        )}
      </section>

      <section>
        <h2 className="mb-3 text-xs font-semibold uppercase tracking-widest text-neutral-500">
          Services
        </h2>
        <div className="grid grid-cols-2 gap-3 md:grid-cols-3 lg:grid-cols-4">
          {services.map((service) => (
            <div key={service.id} className="rounded border border-neutral-800 bg-neutral-900 p-3">
              <div className="flex items-center gap-2">
                <StatusDot health={service.health} />
                <span className="truncate font-medium">{service.name}</span>
              </div>
              <p className="mt-1 text-xs text-neutral-500">
                {service.status}
                {service.health != null && ` · ${(service.health * 100).toFixed(0)}%`}
              </p>
              {service.open_incidents.length > 0 && (
                <Link
                  to={`/incidents/${service.open_incidents[0]}`}
                  className="mt-1 block text-xs text-red-400 hover:underline"
                >
                  {service.open_incidents.length} open incident
                  {service.open_incidents.length > 1 ? "s" : ""}
                </Link>
              )}
            </div>
          ))}
        </div>
      </section>

      {recent.length > 0 && (
        <section>
          <h2 className="mb-3 text-xs font-semibold uppercase tracking-widest text-neutral-500">
            Recently resolved
          </h2>
          <div className="flex flex-col gap-1">
            {recent.map((incident) => (
              <Link
                key={incident.id}
                to={`/incidents/${incident.id}`}
                className="flex items-center gap-3 rounded px-3 py-1.5 text-sm text-neutral-400 hover:bg-neutral-900"
              >
                <SeverityBadge severity={incident.severity} />
                {incident.title}
                <span className="ml-auto text-xs text-neutral-600">{incident.id}</span>
              </Link>
            ))}
          </div>
        </section>
      )}
    </div>
  );
}
