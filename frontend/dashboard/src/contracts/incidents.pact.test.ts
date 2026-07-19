import path from "node:path";
import { describe, expect, it } from "vitest";
import { MatchersV3, PactV3 } from "@pact-foundation/pact";

const { eachLike, like, regex } = MatchersV3;

// consumer-driven contract: the dashboard states what it needs from api-bff;
// the provider verifies these pacts in services/api-bff (PactProviderTest)
const provider = new PactV3({
  consumer: "traya-dashboard",
  provider: "traya-api-bff",
  dir: path.resolve(__dirname, "../../../../contracts/pacts"),
});

const AUTH = {
  Authorization: regex("Bearer .+", "Bearer token"),
};

describe("incidents contract", () => {
  it("lists incidents with the investigation summary shape", async () => {
    provider
      .given("an analyzed incident exists")
      .uponReceiving("a request for the incident list")
      .withRequest({ method: "GET", path: "/api/v1/incidents", headers: AUTH })
      .willRespondWith({
        status: 200,
        headers: { "Content-Type": "application/json" },
        body: {
          data: eachLike({
            id: like("inc_a1"),
            title: like("db.pool.pending anomaly on payment"),
            status: like("analyzed"),
            severity: like("critical"),
            onset_at: like("2026-01-16T10:02:00Z"),
            affected_services: eachLike({
              name: like("payment"),
              role: regex("source|victim", "source"),
            }),
          }),
          page: { has_more: like(false) },
        },
      });
    await provider.executeTest(async (mock) => {
      const response = await fetch(`${mock.url}/api/v1/incidents`, {
        headers: { Authorization: "Bearer token" },
      });
      expect(response.status).toBe(200);
      const body = await response.json();
      expect(body.data[0].affected_services[0].role).toBe("source");
    });
  });

  it("returns incident detail with the analysis payload", async () => {
    provider
      .given("an analyzed incident exists")
      .uponReceiving("a request for incident detail")
      .withRequest({ method: "GET", path: "/api/v1/incidents/inc_a1", headers: AUTH })
      .willRespondWith({
        status: 200,
        body: {
          id: like("inc_a1"),
          status: like("analyzed"),
          analysis: {
            topHypothesis: like("payment pool exhaustion"),
            confidenceLabel: like("High"),
          },
          engine_version: like("rca-1.0.0"),
        },
      });
    await provider.executeTest(async (mock) => {
      const response = await fetch(`${mock.url}/api/v1/incidents/inc_a1`, {
        headers: { Authorization: "Bearer token" },
      });
      const body = await response.json();
      expect(body.analysis.topHypothesis).toBeTruthy();
    });
  });

  it("returns the event-sourced timeline", async () => {
    provider
      .given("an analyzed incident exists")
      .uponReceiving("a request for the incident timeline")
      .withRequest({ method: "GET", path: "/api/v1/incidents/inc_a1/timeline", headers: AUTH })
      .willRespondWith({
        status: 200,
        body: {
          incident_id: like("inc_a1"),
          events: eachLike({
            seq: like(1),
            ts: like("2026-01-16T10:02:00Z"),
            type: like("onset"),
            detail: like("detected change point"),
          }),
        },
      });
    await provider.executeTest(async (mock) => {
      const response = await fetch(`${mock.url}/api/v1/incidents/inc_a1/timeline`, {
        headers: { Authorization: "Bearer token" },
      });
      const body = await response.json();
      expect(body.events[0].seq).toBe(1);
    });
  });
});
