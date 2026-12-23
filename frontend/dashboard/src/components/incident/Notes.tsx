import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "../../api";
import { Button, Card, ErrorState, Input } from "../ui";
import { shortTime } from "../../lib/format";
import { isResponder } from "../../lib/session";

/**
 * Responder notes. They also land on the machine timeline, so this list is the
 * writable view of something the incident already records.
 */
export default function Notes({ incidentId }: { incidentId: string }) {
  const [draft, setDraft] = useState("");
  const queryClient = useQueryClient();
  const key = ["annotations", incidentId];

  const { data: notes, error: loadFailed } = useQuery({
    queryKey: key,
    queryFn: () => api.annotations(incidentId).then((r) => r.data),
  });

  const add = useMutation({
    mutationFn: (body: string) => api.annotate(incidentId, body),
    onSuccess: () => {
      setDraft("");
      queryClient.invalidateQueries({ queryKey: key });
    },
  });

  const submit = () => {
    const body = draft.trim();
    if (body) add.mutate(body);
  };
  const saving = add.isPending;
  const error = add.error ? String(add.error) : null;

  if (loadFailed) return <ErrorState>Couldn’t load the notes on this incident.</ErrorState>;

  return (
    <Card className="p-5">
      {isResponder() && (
        <form
          className="flex flex-wrap items-center gap-2"
          onSubmit={(e) => {
            e.preventDefault();
            submit();
          }}
        >
          <Input
            value={draft}
            onChange={setDraft}
            placeholder="What did you find, or what did you change?"
            ariaLabel="New note"
            className="min-w-64 flex-1"
          />
          <Button variant="primary" type="submit" disabled={saving || !draft.trim()}>
            {saving ? "Adding…" : "Add note"}
          </Button>
        </form>
      )}
      {error && <p className="mt-2 text-[12px] text-crit">{error}</p>}

      {!notes ? (
        <p className="mt-4 text-[13px] text-ink-3">Loading…</p>
      ) : notes.length === 0 ? (
        <p className={`text-[13px] text-ink-3 ${isResponder() ? "mt-4" : ""}`}>
          No notes yet. What you write here ends up in the postmortem.
        </p>
      ) : (
        <ul className="mt-4 flex flex-col gap-3">
          {notes.map((note) => (
            <li key={note.id} className="flex gap-3 text-[13px]">
              <span className="w-20 shrink-0 font-mono text-[12px] text-ink-3 tnum">
                {shortTime(note.created_at)}
              </span>
              <span className="w-24 shrink-0 truncate font-medium text-ink-2">
                {note.created_by}
              </span>
              <span className="text-ink">{note.body}</span>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}
