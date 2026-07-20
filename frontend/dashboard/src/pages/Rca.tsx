import { useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { api, type IncidentDetail } from "../api";
import { Button, Empty, ErrorNote, Input, Loading, Panel, SectionTitle } from "../components/ui";

const VERDICTS = [
  ["correct", "Correct"],
  ["partially_correct", "Partially correct"],
  ["incorrect", "Incorrect"],
] as const;

/** Ranked hypotheses with their receipts, and the feedback that calibrates confidence. */
export default function Rca() {
  const { id } = useParams<{ id: string }>();
  const [incident, setIncident] = useState<IncidentDetail | null>(null);
  const [comment, setComment] = useState("");
  const [sent, setSent] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (id) {
      api
        .incident(id)
        .then(setIncident)
        .catch((e) => setError(String(e)));
    }
  }, [id]);

  if (error) return <ErrorNote>{error}</ErrorNote>;
  if (!incident) return <Loading what="analysis" />;
  const analysis = incident.analysis;

  return (
    <div className="enter flex flex-col gap-8">
      <header>
        <Link to={`/incidents/${id}`} className="text-sm text-slate-500 hover:text-slate-900">
          ← {incident.title}
        </Link>
        <h1 className="mt-2 text-lg font-semibold text-slate-900">Root cause analysis</h1>
        {analysis && (
          <p className="mt-1 text-sm text-slate-500">
            {analysis.competingHypotheses
              ? "Competing hypotheses — the top candidates are too close to call."
              : `${analysis.confidenceLabel} confidence (${analysis.confidence})`}
            <span className="text-slate-400"> · engine {analysis.engineVersion}</span>
          </p>
        )}
      </header>

      {!analysis ? (
        <Empty>No analysis yet for this incident.</Empty>
      ) : (
        <>
          <section>
            <SectionTitle>Ranked candidates</SectionTitle>
            <Panel className="overflow-hidden">
              {analysis.candidates.map((candidate, index) => (
                <div key={index} className="border-b border-slate-100 p-4 last:border-0">
                  <div className="flex items-baseline gap-3">
                    <span className="w-5 shrink-0 text-sm text-slate-400 tnum">{index + 1}</span>
                    <span className="font-medium text-slate-900">
                      {candidate.scored.candidate.description}
                    </span>
                    <span className="ml-auto shrink-0 text-xs text-slate-500">
                      {candidate.scored.candidate.service}
                    </span>
                  </div>
                  <div className="mt-2 flex items-center gap-3 pl-8">
                    <div className="h-1 w-40 overflow-hidden rounded-full bg-slate-100">
                      <div
                        className="h-full bg-indigo-500"
                        style={{ width: `${Math.max(candidate.normalizedScore * 100, 2)}%` }}
                      />
                    </div>
                    <span className="text-xs text-slate-500 tnum">
                      {candidate.scored.score.toFixed(3)}
                    </span>
                  </div>
                  <ul className="mt-2 flex flex-col gap-1 pl-8 text-sm text-slate-600">
                    {candidate.scored.evidence.map((evidence, i) => (
                      <li key={i} className="flex gap-2">
                        <span className="w-14 shrink-0 text-xs lowercase text-slate-400">
                          {evidence.type}
                        </span>
                        <span>{evidence.description}</span>
                      </li>
                    ))}
                  </ul>
                </div>
              ))}
            </Panel>
          </section>

          {analysis.negativeEvidence.length > 0 && (
            <section>
              <SectionTitle>Ruled out</SectionTitle>
              <Panel className="p-4 text-sm text-slate-500">
                {analysis.negativeEvidence.map((negative, index) => (
                  <p key={index}>{negative.description}</p>
                ))}
              </Panel>
            </section>
          )}

          <section>
            <SectionTitle>Was this analysis correct?</SectionTitle>
            <Panel className="p-4">
              {sent ? (
                <p className="text-sm text-slate-600">Recorded “{sent}”. Thanks.</p>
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
                    className="min-w-48 flex-1"
                  />
                </div>
              )}
            </Panel>
          </section>
        </>
      )}
    </div>
  );
}
