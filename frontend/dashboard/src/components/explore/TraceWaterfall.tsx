import { useMemo } from "react";
import type { Span } from "../../api";
import { SERIES } from "../../lib/theme";

interface Row {
  span: Span;
  depth: number;
}

/**
 * Orders spans parent-before-child and assigns depth, so the waterfall reads
 * as call structure rather than as a flat timeline. Spans whose parent is
 * missing from the window are treated as roots — a partial trace still renders.
 */
function flatten(spans: Span[]): Row[] {
  const byParent = new Map<string, Span[]>();
  const ids = new Set(spans.map((s) => s.span_id));
  for (const span of spans) {
    const key = span.parent_span_id && ids.has(span.parent_span_id) ? span.parent_span_id : "";
    byParent.set(key, [...(byParent.get(key) ?? []), span]);
  }
  const rows: Row[] = [];
  const walk = (parent: string, depth: number) => {
    for (const span of (byParent.get(parent) ?? []).sort(
      (a, b) => a.start_millis - b.start_millis,
    )) {
      rows.push({ span, depth });
      walk(span.span_id, depth + 1);
    }
  };
  walk("", 0);
  return rows;
}

export default function TraceWaterfall({ spans }: { spans: Span[] }) {
  const { rows, start, span } = useMemo(() => {
    const flat = flatten(spans);
    const first = Math.min(...spans.map((s) => s.start_millis));
    const last = Math.max(...spans.map((s) => s.start_millis + s.duration_ms));
    return { rows: flat, start: first, span: Math.max(1, last - first) };
  }, [spans]);

  const services = [...new Set(spans.map((s) => s.service))];

  return (
    <div className="divide-y divide-hairline">
      {rows.map(({ span: s, depth }) => {
        const left = ((s.start_millis - start) / span) * 100;
        const width = Math.max((s.duration_ms / span) * 100, 0.5);
        const errored = s.status === "ERROR";
        return (
          <div key={s.span_id} className="flex items-center gap-3 px-4 py-1.5 hover:bg-sunken/60">
            <div className="flex w-[46%] min-w-0 items-center gap-2">
              <span style={{ paddingLeft: depth * 14 }} className="shrink-0" />
              <span
                className="h-2.5 w-0.5 shrink-0 rounded"
                style={{
                  background: SERIES[services.indexOf(s.service) % SERIES.length],
                }}
              />
              <span className="shrink-0 text-[12.5px] text-ink-2">{s.service}</span>
              <span
                className={`truncate font-mono text-[12px] ${errored ? "text-crit" : "text-ink"}`}
                title={s.name}
              >
                {s.name}
              </span>
            </div>

            <div className="relative h-4 flex-1 rounded bg-sunken">
              <div
                className="absolute top-0 h-4 rounded"
                style={{
                  left: `${left}%`,
                  width: `${width}%`,
                  background: errored
                    ? "var(--color-crit)"
                    : SERIES[services.indexOf(s.service) % SERIES.length],
                  opacity: errored ? 1 : 0.85,
                }}
              />
            </div>

            <span className="tnum w-16 shrink-0 text-right text-[12.5px] text-ink-2">
              {s.duration_ms}ms
            </span>
          </div>
        );
      })}
    </div>
  );
}
