import { describe, expect, it } from "vitest";
import { isAdmin, isResponder, readClaims } from "./session";

function token(claims: Record<string, unknown>): string {
  const payload = btoa(JSON.stringify(claims)).replace(/\+/g, "-").replace(/\//g, "_");
  return `header.${payload}.signature`;
}

describe("session claims", () => {
  it("reads tenant and role from a token", () => {
    expect(readClaims(token({ tenant: "tnt_acme", role: "responder" }))).toMatchObject({
      tenant: "tnt_acme",
      role: "responder",
    });
  });

  it("treats a missing or unreadable token as no claims", () => {
    expect(readClaims(null)).toEqual({});
    expect(readClaims("not-a-jwt")).toEqual({});
    expect(readClaims("header..signature")).toEqual({});
  });

  it("grants responder actions to responders and admins only", () => {
    expect(isResponder({ role: "responder" })).toBe(true);
    expect(isResponder({ role: "admin" })).toBe(true);
    expect(isResponder({ role: "viewer" })).toBe(false);
    expect(isResponder({})).toBe(false);
  });

  it("keeps admin narrower than responder", () => {
    expect(isAdmin({ role: "admin" })).toBe(true);
    expect(isAdmin({ role: "responder" })).toBe(false);
  });
});
