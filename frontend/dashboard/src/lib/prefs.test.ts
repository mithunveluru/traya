import { beforeEach, describe, expect, it, vi } from "vitest";
import { prune } from "./prefs";

// prefs talks to localStorage and broadcasts on window; stub both rather than
// pull in a DOM environment for two globals
const store = new Map<string, string>();
vi.stubGlobal("localStorage", {
  getItem: (k: string) => store.get(k) ?? null,
  setItem: (k: string, v: string) => void store.set(k, v),
  removeItem: (k: string) => void store.delete(k),
});
vi.stubGlobal("window", { dispatchEvent: () => true });

const recents = (...ids: string[]) =>
  JSON.stringify(ids.map((id) => ({ id, title: id, severity: "low" })));

describe("prune", () => {
  beforeEach(() => store.clear());

  it("drops pinned and recent entries whose incident is gone", () => {
    store.set("traya_recents", recents("inc_live", "inc_dead"));
    store.set("traya_favourites", JSON.stringify(["inc_dead", "inc_live"]));

    prune(["inc_live"]);

    expect(JSON.parse(store.get("traya_recents")!)).toEqual([
      { id: "inc_live", title: "inc_live", severity: "low" },
    ]);
    expect(JSON.parse(store.get("traya_favourites")!)).toEqual(["inc_live"]);
  });

  it("leaves storage untouched when every entry is still live", () => {
    store.set("traya_recents", recents("inc_a"));
    store.set("traya_favourites", JSON.stringify(["inc_a"]));
    const before = store.get("traya_recents");

    prune(["inc_a", "inc_b"]);

    expect(store.get("traya_recents")).toBe(before);
    expect(JSON.parse(store.get("traya_favourites")!)).toEqual(["inc_a"]);
  });
});
