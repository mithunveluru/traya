import type { GraphEdge, GraphNode } from "../api";

export interface Positioned {
  name: string;
  x: number;
  y: number;
}

/**
 * Layered left-to-right layout: roots (never called) in column 0, everything
 * else at 1 + the deepest caller. Cycles cap at the node count. Good enough
 * for 10²-node graphs; a layout library is not worth its weight yet.
 */
export function layerLayout(nodes: GraphNode[], edges: GraphEdge[]): Positioned[] {
  const callers = new Map<string, string[]>();
  for (const edge of edges) {
    const list = callers.get(edge.callee) ?? [];
    list.push(edge.caller);
    callers.set(edge.callee, list);
  }
  const depth = new Map<string, number>();
  const resolve = (name: string, seen: Set<string>): number => {
    const cached = depth.get(name);
    if (cached !== undefined) {
      return cached;
    }
    if (seen.has(name)) {
      return 0;
    }
    seen.add(name);
    const parents = callers.get(name) ?? [];
    const value =
      parents.length === 0 ? 0 : 1 + Math.max(...parents.map((p) => resolve(p, seen)));
    depth.set(name, Math.min(value, nodes.length));
    return depth.get(name)!;
  };
  for (const node of nodes) {
    resolve(node.name, new Set());
  }
  const byColumn = new Map<number, string[]>();
  for (const node of nodes) {
    const column = depth.get(node.name) ?? 0;
    const list = byColumn.get(column) ?? [];
    list.push(node.name);
    byColumn.set(column, list);
  }
  const positioned: Positioned[] = [];
  for (const [column, names] of byColumn) {
    names.sort();
    names.forEach((name, row) => {
      positioned.push({ name, x: column * 240, y: row * 110 });
    });
  }
  return positioned;
}
