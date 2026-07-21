import { Link } from "react-router-dom";
import { ArrowRight } from "lucide-react";
import type { IncidentSummary } from "../api";
import { Card, ConfidenceRing, RoleTag, Severity, Status } from "./ui/display";
import { relativeTime } from "../lib/format";

/**
 * The active-incident unit on the dashboard. It answers the three questions in
 * reading order: what happened, why we think so, what to do next.
 */
export default function IncidentCard({ incident }: { incident: IncidentSummary }) {
  const source = incident.affected_services.find((s) => s.role === "source");
  return (
    <Card interactive accent={incident.severity === "critical" ? "crit" : undefined}>
      <Link to={`/incidents/${incident.id}`} className="block p-5">
        <div className="flex flex-wrap items-center gap-2.5">
          <Severity level={incident.severity} />
          <Status value={incident.status} />
          <span className="ml-auto text-[12px] text-ink-3 tnum">
            started {relativeTime(incident.onset_at)} ago
          </span>
        </div>

        <h3 className="mt-3 text-[16px] font-semibold leading-snug tracking-[-0.005em] text-ink">
          {incident.title}
        </h3>

        <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1.5">
          {incident.affected_services.map((service) => (
            <span key={service.name} className="flex items-center gap-1.5 text-[13px] text-ink-2">
              {service.name}
              <RoleTag role={service.role} />
            </span>
          ))}
        </div>

        {incident.top_hypothesis ? (
          <div className="mt-4 flex items-center gap-4 rounded-[10px] border border-hairline bg-sunken/60 p-3.5">
            <div className="min-w-0 flex-1">
              <div className="text-[11px] font-medium uppercase tracking-wider text-ink-3">
                Likely cause
              </div>
              <p className="mt-1 truncate text-[13px] text-ink">{incident.top_hypothesis}</p>
              {source && (
                <p className="mt-0.5 text-[12px] text-ink-3">
                  originating in <span className="text-ink-2">{source.name}</span>
                </p>
              )}
            </div>
            {incident.confidence !== undefined && incident.confidence_label && (
              <ConfidenceRing value={incident.confidence} label={incident.confidence_label} />
            )}
          </div>
        ) : (
          <div className="mt-4 flex items-center gap-2 rounded-[10px] border border-dashed border-hairline-strong p-3.5 text-[13px] text-ink-2">
            <span className="h-1.5 w-1.5 animate-pulse rounded-full bg-brand" />
            Correlating signals — analysis in progress
          </div>
        )}

        <div className="mt-4 inline-flex items-center gap-1.5 text-[13px] font-medium text-brand">
          Investigate
          <ArrowRight
            size={14}
            className="transition-transform duration-150 group-hover:translate-x-0.5"
          />
        </div>
      </Link>
    </Card>
  );
}
