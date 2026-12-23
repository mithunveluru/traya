import { useState } from "react";
import { CheckCheck, CircleCheck, RotateCcw, UserPlus } from "lucide-react";
import { useMutation } from "@tanstack/react-query";
import { api, type IncidentDetail } from "../../api";
import { Button, Input } from "../ui";
import { isResponder } from "../../lib/session";

/**
 * What a responder can do to an incident, in the order they usually do it.
 *
 * <p>Actions are optimistic about nothing: each one refetches the incident, so
 * the header always shows what the server actually recorded.
 */
export default function ResponderBar({
  incident,
  onChanged,
}: {
  incident: IncidentDetail;
  onChanged: () => void;
}) {
  const [assigning, setAssigning] = useState(false);
  const [assignee, setAssignee] = useState(incident.assignee ?? "");

  // one mutation for every action; `variables` names the one in flight, so the
  // per-button busy state comes free rather than from a parallel string
  const action = useMutation({
    mutationFn: ({ call }: { name: string; call: () => Promise<unknown> }) => call(),
    onSuccess: () => {
      setAssigning(false);
      onChanged();
    },
  });

  if (!isResponder()) {
    return (
      <p className="text-[12px] text-ink-3">
        Viewer access — acknowledging and resolving need the responder role.
      </p>
    );
  }

  const run = (name: string, call: () => Promise<unknown>) => action.mutate({ name, call });
  const busy = action.isPending ? (action.variables?.name ?? null) : null;
  const error = action.error ? String(action.error.message ?? action.error) : null;

  const resolved = incident.status === "resolved";
  const acknowledged = Boolean(incident.acknowledged_at);

  return (
    <div className="flex flex-col items-end gap-2">
      <div className="flex flex-wrap items-center justify-end gap-2">
        {!resolved && (
          <Button
            size="sm"
            variant={acknowledged ? "secondary" : "primary"}
            disabled={acknowledged || busy !== null}
            onClick={() => run("ack", () => api.acknowledge(incident.id))}
            title={acknowledged ? `Acknowledged by ${incident.acknowledged_by}` : undefined}
          >
            <CheckCheck size={14} />
            {acknowledged ? "Acknowledged" : busy === "ack" ? "Acknowledging…" : "Acknowledge"}
          </Button>
        )}

        <Button size="sm" disabled={busy !== null} onClick={() => setAssigning((open) => !open)}>
          <UserPlus size={14} />
          {incident.assignee ? "Reassign" : "Assign"}
        </Button>

        {resolved ? (
          <Button
            size="sm"
            disabled={busy !== null}
            onClick={() => run("reopen", () => api.reopen(incident.id))}
          >
            <RotateCcw size={14} />
            {busy === "reopen" ? "Reopening…" : "Reopen"}
          </Button>
        ) : (
          <Button
            size="sm"
            disabled={busy !== null}
            onClick={() => run("resolve", () => api.resolve(incident.id))}
          >
            <CircleCheck size={14} />
            {busy === "resolve" ? "Resolving…" : "Resolve"}
          </Button>
        )}
      </div>

      {assigning && (
        <form
          className="flex items-center gap-2"
          onSubmit={(e) => {
            e.preventDefault();
            if (assignee.trim()) {
              run("assign", () => api.assign(incident.id, assignee.trim()));
            }
          }}
        >
          <Input
            value={assignee}
            onChange={setAssignee}
            placeholder="team or person"
            ariaLabel="Assignee"
            className="w-48 text-[13px]"
          />
          <Button size="sm" variant="primary" type="submit" disabled={busy !== null}>
            {busy === "assign" ? "Saving…" : "Save"}
          </Button>
        </form>
      )}

      {error && <p className="max-w-xs text-right text-[12px] text-crit">{error}</p>}
    </div>
  );
}
