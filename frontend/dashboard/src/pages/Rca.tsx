import { useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { api, type IncidentDetail } from "../api";
import { shortTime } from "../lib/format";

const VERDICTS = [
  ["correct", "Correct"],
  ["partially_correct", "Partially correct"],
  ["incorrect", "Incorrect"],
] as const;

/** Ranked hypotheses with receipts, and the feedback loop that calibrates confidence (ADR-6). */
export default function Rca() {
  const { id } = useParams<{ id: string }>();
  const [incident, setIncident] = useState<IncidentDetail | null>(null);
  const [comment, setComment] = useState("");
  const [sent, setSent] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (id) {
      api.incident(id).then(setIncident).catch((e) => setError(String(e)));
    }
  }, [id]);

  if (error) {
    return <p className="text-sm text-red-400">{error}</p>;
  }
  if (!incident) {
    return <p className="text-sm text-neutral-500">Loading…</p>;
  }
  const analysis = incident.analysis;
  if (!analysis) {
    return <p className="text-sm text-neutral-500">No analysis yet for {incident.title}.</p>;
  }
  return (
    <div className="flex flex-col gap-6">
      <header>
        <Link to={`/incidents/${id}`} className="text-xs text-neutral-500 hover:underline">
          ← {incident.title}
        </Link>
        <h1 className="mt-1 text-lg font-semibold">Root cause analysis</h1>
        <p className="text-sm text-neutral-400">
          {analysis.competingHypotheses
            ? "Competing hypotheses — the top candidates are too close to call."
            : `Confidence ${analysis.confidenceLabel} (${analysis.confidence})`}
          <span className="ml-2 text-xs text-neutral-600">engine {analysis.engineVersion}</span>
        </p>
      </header>

      <ol className="flex flex-col gap-3">
        {analysis.candidates.map((candidate, index) => (
          <li key={index} className="rounded border border-neutral-800 bg-neutral-900 p-4">
            <div className="flex items-baseline gap-3">
              <span className="text-lg font-semibold text-neutral-500">#{index + 1}</span>
              <span className="font-medium">{candidate.scored.candidate.description}</span>
              <span className="ml-auto shrink-0 text-xs text-neutral-500">
                {candidate.scored.candidate.service}
              </span>
            </div>
            <div className="mt-2 flex items-center gap-2">
              <div className="h-1.5 flex-1 overflow-hidden rounded bg-neutral-800">
                <div
                  className="h-full bg-amber-600"
                  style={{ width: `${candidate.normalizedScore * 100}%` }}
                />
              </div>
              <span className="w-12 text-right text-xs tabular-nums text-neutral-400">
                {candidate.scored.score.toFixed(3)}
              </span>
            </div>
            <ul className="mt-2 flex flex-col gap-1 text-sm text-neutral-400">
              {candidate.scored.evidence.map((evidence, evidenceIndex) => (
                <li key={evidenceIndex}>
                  <span className="mr-1.5 rounded bg-neutral-800 px-1.5 py-0.5 text-[10px] uppercase">
                    {evidence.type}
                  </span>
                  {evidence.description}
                </li>
              ))}
            </ul>
          </li>
        ))}
      </ol>

      {analysis.negativeEvidence.length > 0 && (
        <section className="rounded border border-dashed border-neutral-800 p-4 text-sm text-neutral-500">
          <h2 className="mb-1 text-xs font-semibold uppercase tracking-widest">Ruled out</h2>
          {analysis.negativeEvidence.map((negative, index) => (
            <p key={index}>{negative.description}</p>
          ))}
        </section>
      )}

      <section className="rounded border border-neutral-800 bg-neutral-900 p-4">
        <h2 className="mb-2 text-xs font-semibold uppercase tracking-widest text-neutral-500">
          Was this analysis right?
        </h2>
        {sent ? (
          <p className="text-sm text-emerald-400">Thanks — recorded "{sent}".</p>
        ) : (
          <div className="flex flex-wrap items-center gap-2">
            {VERDICTS.map(([verdict, label]) => (
              <button
                key={verdict}
                className="rounded border border-neutral-700 px-3 py-1.5 text-sm hover:border-amber-600 hover:text-amber-400"
                onClick={() =>
                  api
                    .feedback(id!, verdict, comment)
                    .then(() => setSent(label))
                    .catch((e) => setError(String(e)))
                }
              >
                {label}
              </button>
            ))}
            <input
              className="min-w-48 flex-1 rounded border border-neutral-700 bg-neutral-950 px-3 py-1.5 text-sm"
              placeholder="optional comment"
              value={comment}
              onChange={(e) => setComment(e.target.value)}
            />
          </div>
        )}
      </section>

      <p className="text-xs text-neutral-600">
        Incident onset {shortTime(incident.onset_at)} · confidence is a heuristic score, not a
        probability.
      </p>
    </div>
  );
}
