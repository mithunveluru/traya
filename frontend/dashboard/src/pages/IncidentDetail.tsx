import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { Link, useLocation, useParams } from "react-router-dom";
import { AlertTriangle, Star } from "lucide-react";
import { motion } from "framer-motion";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, type IncidentDetail as Detail } from "../api";
import {
  Button,
  Card,
  CardSkeleton,
  ConfidenceRing,
  EmptyState,
  ErrorState,
  Input,
  RoleTag,
  RouteTabs,
  Section,
  Severity,
  Skeleton,
  Status,
} from "../components/ui";
import { Meter } from "../components/ui/meter";
import Breadcrumbs from "../components/nav/Breadcrumbs";
// D3 and React Flow live behind tabs most visits never open — loading them
// with the page would put two canvas libraries on the critical path
const EvidenceGraph = lazy(() => import("../components/incident/EvidenceGraph"));
const ReplayChart = lazy(() => import("../components/incident/ReplayChart"));
import ResponderBar from "../components/incident/ResponderBar";
import Notes from "../components/incident/Notes";
import Postmortem from "../components/incident/Postmortem";
import Deliveries from "../components/incident/Deliveries";
import { shortTime } from "../lib/format";
import { qk } from "../lib/queryClient";
import { riseIn, staggerParent } from "../lib/motion";
import { noteVisit, useFavourites } from "../lib/prefs";

const VERDICTS = [
  ["correct", "Correct"],
  ["partially_correct", "Partially correct"],
  ["incorrect", "Incorrect"],
] as const;

/**
 * The heart of the product. One header carries the incident's identity; tabs
 * are routes, so every view stays deep-linkable and shareable.
 */
export default function IncidentDetail() {
  const { id } = useParams<{ id: string }>();
  const { pathname } = useLocation();
  const queryClient = useQueryClient();
  const { isFavourite, toggle } = useFavourites();

  const tab = pathname.endsWith("/rca")
    ? "rca"
    : pathname.endsWith("/replay")
      ? "replay"
      : pathname.endsWith("/postmortem")
        ? "postmortem"
        : "overview";

  const { data: incident, error } = useQuery({
    queryKey: ["incident", id],
    queryFn: () => api.incident(id!),
    enabled: Boolean(id),
  });

  // a fetch failure is not "no events recorded", so its error stays separate
  const timelineQuery = useQuery({
    queryKey: ["timeline", id],
    queryFn: () => api.timeline(id!).then((r) => r.events),
    enabled: Boolean(id),
  });
  const timeline = timelineQuery.data ?? [];

  // replay is only fetched once its tab is opened — it is the heaviest payload
  const replayQuery = useQuery({
    queryKey: ["replay", id],
    queryFn: () => api.replay(id!),
    enabled: Boolean(id) && tab === "replay",
  });

  useEffect(() => {
    if (incident) {
      noteVisit({ id: incident.id, title: incident.title, severity: incident.severity });
    }
  }, [incident]);

  /** Responder actions mutate the incident server-side; re-read it and the timeline. */
  const reload = useCallback(() => {
    queryClient.invalidateQueries({ queryKey: ["incident", id] });
    queryClient.invalidateQueries({ queryKey: ["timeline", id] });
    queryClient.invalidateQueries({ queryKey: qk.incidents });
  }, [queryClient, id]);

  if (error) return <ErrorState>{String(error)}</ErrorState>;

  if (!incident) {
    return (
      <div className="flex flex-col gap-6">
        <Skeleton className="h-4 w-24" />
        <Skeleton className="h-7 w-96" />
        <CardSkeleton height={140} />
        <CardSkeleton height={260} />
      </div>
    );
  }

  const analysis = incident.analysis;
  const pinned = isFavourite(incident.id);

  return (
    <div>
      <Breadcrumbs trail={[{ label: "Incidents", to: "/incidents" }, { label: incident.title }]} />

      <header className="mb-6 mt-3">
        <div className="flex flex-wrap items-start gap-3">
          <div className="min-w-0 flex-1">
            <div className="mb-2 flex flex-wrap items-center gap-2">
              <Severity level={incident.severity} />
              <Status value={incident.status} />
              <span className="text-[12px] text-ink-3 tnum">
                onset {shortTime(incident.onset_at)}
              </span>
              {incident.acknowledged_at && (
                <span className="text-[12px] text-ink-3">
                  acked by {incident.acknowledged_by} at {shortTime(incident.acknowledged_at)}
                </span>
              )}
              {incident.assignee && (
                <span className="text-[12px] text-ink-2">assigned to {incident.assignee}</span>
              )}
            </div>
            <h1 className="text-[22px] font-semibold leading-tight tracking-[-0.01em] text-ink">
              {incident.title}
            </h1>
            <div className="mt-2.5 flex flex-wrap items-center gap-x-3 gap-y-1.5">
              {incident.affected_services.map((service) => (
                <span
                  key={service.name}
                  className="flex items-center gap-1.5 text-[13px] text-ink-2"
                >
                  {service.name}
                  <RoleTag role={service.role} />
                </span>
              ))}
            </div>
          </div>
          <div className="flex flex-col items-end gap-2">
            <ResponderBar incident={incident} onChanged={reload} />
            <Button
              size="sm"
              onClick={() => toggle(incident.id)}
              aria-pressed={pinned}
              className={pinned ? "text-warn" : ""}
            >
              <Star size={14} fill={pinned ? "currentColor" : "none"} />
              {pinned ? "Pinned" : "Pin"}
            </Button>
          </div>
        </div>
      </header>

      <RouteTabs
        tabs={[
          { to: `/incidents/${id}`, label: "Overview", end: true },
          { to: `/incidents/${id}/rca`, label: "Root cause" },
          { to: `/incidents/${id}/replay`, label: "Replay" },
          { to: `/incidents/${id}/postmortem`, label: "Postmortem" },
        ]}
      />

      {analysis?.degradedSources && analysis.degradedSources.length > 0 && (
        <Card className="mt-5 flex items-start gap-3 p-4">
          <AlertTriangle size={16} className="mt-0.5 shrink-0 text-warn" />
          <p className="text-[13px] leading-relaxed text-ink-2">
            This analysis ran while {analysis.degradedSources.join(", ")}{" "}
            {analysis.degradedSources.length > 1 ? "were" : "was"} unavailable. The confidence below
            is based on partial evidence — treat it as a floor, not a verdict.
          </p>
        </Card>
      )}

      {tab === "overview" && (
        <>
          <Section title="Conclusion">
            {analysis ? (
              <Card accent="brand" className="p-5">
                <div className="flex flex-wrap items-start justify-between gap-5">
                  <div className="min-w-0 flex-1">
                    <div className="text-[11px] font-medium uppercase tracking-wider text-ink-3">
                      Likely cause
                    </div>
                    <p className="mt-1.5 text-[15px] leading-relaxed text-ink">
                      {analysis.topHypothesis}
                    </p>
                    <p className="mt-2 text-[13px] leading-relaxed text-ink-2">
                      {analysis.competingHypotheses
                        ? "Top candidates scored too closely to separate — treat this as competing hypotheses rather than a conclusion."
                        : "Confidence is a heuristic score from the evidence below, not a probability."}
                    </p>
                  </div>
                  <ConfidenceRing value={analysis.confidence} label={analysis.confidenceLabel} />
                </div>
                <div className="mt-4 flex gap-4 border-t border-hairline pt-4 text-[13px]">
                  <Link
                    to={`/incidents/${id}/rca`}
                    className="font-medium text-brand hover:underline"
                  >
                    See the ranked analysis →
                  </Link>
                  <Link to={`/incidents/${id}/replay`} className="text-ink-2 hover:text-ink">
                    Replay the failure →
                  </Link>
                </div>
              </Card>
            ) : (
              <Card className="flex items-center gap-2.5 p-5 text-[13px] text-ink-2">
                <span className="h-1.5 w-1.5 animate-pulse rounded-full bg-brand" />
                Correlating signals across the blast radius — the conclusion appears here when
                analysis completes.
              </Card>
            )}
          </Section>

          <Section title="Notes" hint="these end up in the postmortem">
            <Notes incidentId={incident.id} />
          </Section>

          <Section title="Who was told" hint="one notification per lifecycle transition">
            <Deliveries incidentId={incident.id} />
          </Section>

          <Section title="Timeline" hint={`${timeline.length} events`}>
            {timelineQuery.error ? (
              <ErrorState>Couldn’t load the incident timeline.</ErrorState>
            ) : (
              <Card className="overflow-hidden">
                <ol className="relative">
                  {timeline.map((event, i) => (
                    <li
                      key={event.seq}
                      className="relative flex flex-wrap gap-x-4 gap-y-1 px-5 py-3"
                    >
                      {i < timeline.length - 1 && (
                        <span
                          className="absolute left-[26px] top-9 h-full w-px bg-hairline"
                          aria-hidden
                        />
                      )}
                      <span className="relative z-10 mt-1 flex h-2.5 w-2.5 shrink-0 rounded-full bg-surface ring-2 ring-brand" />
                      <span className="w-20 shrink-0 font-mono text-[12px] text-ink-3 tnum">
                        {shortTime(event.ts)}
                      </span>
                      <span className="w-20 shrink-0 text-[12px] capitalize text-ink-3">
                        {event.type}
                      </span>
                      <span className="w-28 shrink-0 truncate text-[13px] text-ink-2">
                        {event.service ?? "—"}
                      </span>
                      <span className="min-w-0 flex-1 basis-full pl-[42px] text-[13px] text-ink sm:basis-auto sm:pl-0">
                        {event.detail}
                      </span>
                    </li>
                  ))}
                </ol>
              </Card>
            )}
          </Section>
        </>
      )}

      {tab === "rca" && <RootCause incident={incident} />}

      {tab === "postmortem" && <Postmortem incidentId={incident.id} />}

      {tab === "replay" &&
        (replayQuery.error ? (
          <ErrorState>
            Couldn’t load the replay — the telemetry store may be unavailable. This is not the same
            as an empty window.
          </ErrorState>
        ) : !replayQuery.data ? (
          <CardSkeleton height={380} />
        ) : replayQuery.data.series.length === 0 ? (
          <EmptyState
            title="No telemetry in this window"
            description="Replay draws the metrics recorded around the incident onset. Nothing was stored for this window — check that the stream processor was running when the incident opened."
          />
        ) : (
          <Suspense fallback={<CardSkeleton height={380} />}>
            <ReplayChart replay={replayQuery.data} />
          </Suspense>
        ))}
    </div>
  );
}

function RootCause({ incident }: { incident: Detail }) {
  const { id } = useParams<{ id: string }>();
  const [comment, setComment] = useState("");
  const [sent, setSent] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const analysis = incident.analysis;

  if (!analysis) {
    return (
      <EmptyState
        title="Analysis hasn’t completed"
        description="Traya correlates the blast radius when an incident opens. If this persists, check that the intelligence service is running and consuming incidents.events."
      />
    );
  }

  return (
    <>
      <Section title="Ranked candidates" hint={`engine ${analysis.engineVersion}`}>
        {/* the ranking is ordered evidence, so it assembles in rank order —
            30ms apart, below the threshold of feeling like a queue */}
        <Card className="divide-y divide-hairline">
          <motion.div variants={staggerParent} initial="hidden" animate="visible">
            {analysis.candidates.map((candidate, index) => (
              <motion.div key={index} variants={riseIn} className="p-5">
                <div className="flex items-baseline gap-3">
                  <span className="w-4 shrink-0 text-[13px] text-ink-3 tnum">{index + 1}</span>
                  <span className="text-[14px] font-medium text-ink">
                    {candidate.scored.candidate.description}
                  </span>
                  <span className="ml-auto shrink-0 text-[12px] text-ink-3">
                    {candidate.scored.candidate.service}
                  </span>
                </div>
                <div className="mt-2.5 flex items-center gap-3 pl-7">
                  <Meter
                    value={candidate.normalizedScore}
                    label={`Score for ${candidate.scored.candidate.description}`}
                    width="w-48"
                    className="h-1.5"
                  />
                  <span className="text-[12px] text-ink-3 tnum">
                    {candidate.scored.score.toFixed(3)}
                  </span>
                </div>
                <ul className="mt-3 flex flex-col gap-1.5 pl-7">
                  {candidate.scored.evidence.map((evidence, i) => (
                    <li key={i} className="flex gap-2.5 text-[13px]">
                      <span className="w-16 shrink-0 text-[11px] uppercase tracking-wider text-ink-3">
                        {evidence.type}
                      </span>
                      <span className="text-ink-2">{evidence.description}</span>
                    </li>
                  ))}
                </ul>
              </motion.div>
            ))}
          </motion.div>
        </Card>
      </Section>

      <Section title="Evidence graph" hint="dashed edges were ruled out">
        <Suspense fallback={<CardSkeleton height={420} />}>
          <EvidenceGraph incident={incident} analysis={analysis} />
        </Suspense>
      </Section>

      {analysis.negativeEvidence.length > 0 && (
        <Section title="Ruled out">
          <Card className="p-5">
            {analysis.negativeEvidence.map((negative, index) => (
              <p key={index} className="text-[13px] text-ink-2">
                {negative.description}
              </p>
            ))}
          </Card>
        </Section>
      )}

      <Section title="Was this correct?" hint="calibrates future confidence">
        <Card className="p-5">
          {sent ? (
            <p className="text-[13px] text-ink-2">
              Recorded “{sent}”. Thanks — this feeds the calibration corpus.
            </p>
          ) : (
            <div className="flex flex-wrap items-center gap-2">
              {VERDICTS.map(([verdict, label]) => (
                <Button
                  key={verdict}
                  onClick={() =>
                    api
                      .feedback(id!, verdict, comment)
                      .then(() => setSent(label))
                      .catch((e) => setError(String(e)))
                  }
                >
                  {label}
                </Button>
              ))}
              <Input
                value={comment}
                onChange={setComment}
                placeholder="Optional comment"
                ariaLabel="Feedback comment"
                className="min-w-52 flex-1"
              />
            </div>
          )}
          {error && <p className="mt-2 text-[12px] text-crit">{error}</p>}
        </Card>
      </Section>
    </>
  );
}
