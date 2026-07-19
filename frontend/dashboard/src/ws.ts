import { useEffect, useState } from "react";
import { tokenStore } from "./api";

export interface LiveIncidentEvent {
  incident_id: string;
  kind: "OPENED" | "UPDATED" | "ANALYZED" | "RESOLVED";
  occurred_at_millis: number;
  detail: Record<string, string>;
}

// one app-wide connection: per-component sockets churn under StrictMode's
// dev double-mount and waste server fan-out; subscribers come and go, the
// socket stays for the page's lifetime and reconnects with a delay
type Listener = (event: LiveIncidentEvent) => void;
const listeners = new Set<Listener>();
let socket: WebSocket | null = null;
let retryTimer: number | undefined;

function ensureConnected() {
  if (
    socket &&
    (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)
  ) {
    return;
  }
  const token = tokenStore.get();
  if (!token) {
    return;
  }
  const protocol = window.location.protocol === "https:" ? "wss" : "ws";
  socket = new WebSocket(
    `${protocol}://${window.location.host}/api/v1/stream/incidents?token=${token}`,
  );
  socket.onmessage = (message) => {
    const event: LiveIncidentEvent = JSON.parse(message.data);
    listeners.forEach((listener) => listener(event));
  };
  socket.onclose = () => {
    socket = null;
    if (listeners.size > 0) {
      window.clearTimeout(retryTimer);
      retryTimer = window.setTimeout(ensureConnected, 3_000);
    }
  };
}

/** Live incident push; `latest` is the most recent event, `tick` bumps on every event. */
export function useIncidentStream(): { latest: LiveIncidentEvent | null; tick: number } {
  const [latest, setLatest] = useState<LiveIncidentEvent | null>(null);
  const [tick, setTick] = useState(0);

  useEffect(() => {
    const listener: Listener = (event) => {
      setLatest(event);
      setTick((t) => t + 1);
    };
    listeners.add(listener);
    ensureConnected();
    return () => {
      listeners.delete(listener);
    };
  }, []);

  return { latest, tick };
}
