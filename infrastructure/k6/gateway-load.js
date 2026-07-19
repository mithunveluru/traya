import http from "k6/http";
import { check } from "k6";
import { Counter } from "k6/metrics";

// Drives the telemetry gateway past its in-flight budget and asserts it
// LOAD-SHEDS (429) rather than failing (5xx / dropped connections / OOM).
// Graceful degradation, not collapse, is the pass condition.
//
// Run against a gateway started with a low GATEWAY_MAX_IN_FLIGHT so ordinary
// load reliably exceeds it. 202 (accepted) and 429 (shed) are both healthy;
// anything else is a real failure.

const GATEWAY = __ENV.GATEWAY || "http://localhost:8095";
const TOKEN = __ENV.TRAYA_INGEST_TOKEN || "local-dev-token";

const accepted = new Counter("signals_accepted");
const shed = new Counter("signals_shed");

http.setResponseCallback(http.expectedStatuses(202, 429));

export const options = {
  stages: [
    { duration: "10s", target: 50 },
    { duration: "30s", target: 300 }, // well past the budget → shedding must engage
    { duration: "10s", target: 0 },
  ],
  thresholds: {
    // no true failures: no 5xx, no timeouts, no refused connections
    http_req_failed: ["rate<0.01"],
    // shedding must actually engage under peak — a silent OOM would show 0
    signals_shed: ["count>0"],
    checks: ["rate>0.99"],
  },
};

export default function () {
  const now = Date.now() * 1e6;
  const body = JSON.stringify([
    { serviceName: "loadgen", name: "load.metric", timestampUnixNano: now, value: Math.random() * 100 },
  ]);
  const res = http.post(`${GATEWAY}/telemetry/metrics`, body, {
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${TOKEN}` },
  });
  check(res, {
    "not a server error": (r) => r.status < 500,
    "shed or accepted": (r) => r.status === 202 || r.status === 429,
  });
  if (res.status === 202) accepted.add(1);
  if (res.status === 429) shed.add(1);
}
