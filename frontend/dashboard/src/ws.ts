import { useEffect, useState } from "react";
import { tokenStore } from "./api";

export interface LiveIncidentEvent {
  incident_id: string;
  kind: "OPENED" | "UPDATED" | "ANALYZED" | "RESOLVED";
  occurred_at_millis: number;
  detail: Record<string, string>;
}

/** Live incident push; `latest` is the most recent event, `tick` bumps on every event. */
export function useIncidentStream(): { latest: LiveIncidentEvent | null; tick: number } {
  const [latest, setLatest] = useState<LiveIncidentEvent | null>(null);
  const [tick, setTick] = useState(0);

  useEffect(() => {
    const token = tokenStore.get();
    if (!token) {
      return;
    }
    const protocol = window.location.protocol === "https:" ? "wss" : "ws";
    let socket: WebSocket | null = null;
    let retry: number | undefined;
    let closed = false;

    const connect = () => {
      socket = new WebSocket(
        `${protocol}://${window.location.host}/api/v1/stream/incidents?token=${token}`,
      );
      socket.onmessage = (message) => {
        setLatest(JSON.parse(message.data));
        setTick((t) => t + 1);
      };
      socket.onclose = () => {
        if (!closed) {
          retry = window.setTimeout(connect, 3_000);
        }
      };
    };
    connect();
    return () => {
      closed = true;
      window.clearTimeout(retry);
      socket?.close();
    };
  }, []);

  return { latest, tick };
}
