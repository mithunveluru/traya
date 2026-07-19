import { describe, expect, it } from "vitest";
import { layerLayout } from "./graphLayout";
import type { GraphEdge, GraphNode } from "../api";

const node = (name: string): GraphNode => ({ name, type: "service", health: 1 });
const edge = (caller: string, callee: string): GraphEdge => ({
  caller,
  callee,
  weight: 1,
  errorRate: 0,
  latencyMs: 1,
  health: 1,
});

describe("layerLayout", () => {
  it("places roots left and dependencies deeper", () => {
    const positions = layerLayout(
      [node("edge"), node("checkout"), node("payment")],
      [edge("edge", "checkout"), edge("checkout", "payment")],
    );
    const x = Object.fromEntries(positions.map((p) => [p.name, p.x]));
    expect(x["edge"]).toBe(0);
    expect(x["checkout"]).toBeGreaterThan(x["edge"]);
    expect(x["payment"]).toBeGreaterThan(x["checkout"]);
  });

  it("separates rows within a column", () => {
    const positions = layerLayout(
      [node("a"), node("b"), node("shared")],
      [edge("a", "shared"), edge("b", "shared")],
    );
    const roots = positions.filter((p) => p.x === 0);
    expect(roots).toHaveLength(2);
    expect(new Set(roots.map((p) => p.y)).size).toBe(2);
  });

  it("survives cycles", () => {
    const positions = layerLayout([node("a"), node("b")], [edge("a", "b"), edge("b", "a")]);
    expect(positions).toHaveLength(2);
  });
});
