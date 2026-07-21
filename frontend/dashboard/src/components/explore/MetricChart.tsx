import { useEffect, useMemo, useRef, useState } from "react";
import * as d3 from "d3";
import type { ReplaySeries } from "../../api";
import { shortValue } from "../../lib/format";
import { color, SERIES } from "../../lib/theme";

const PAD = { left: 52, right: 16, top: 12, bottom: 24 };
const HEIGHT = 300;

/**
 * Multi-series line chart on one shared axis. Every series here is the same
 * metric from a different service, so they share a scale — unlike the replay
 * lanes, where each signal has its own unit and gets its own axis.
 */
export default function MetricChart({ series }: { series: ReplaySeries[] }) {
  const wrapRef = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(880);
  const [hoverX, setHoverX] = useState<number | null>(null);

  useEffect(() => {
    if (!wrapRef.current) return;
    const observer = new ResizeObserver(([entry]) => setWidth(entry.contentRect.width));
    observer.observe(wrapRef.current);
    return () => observer.disconnect();
  }, []);

  const model = useMemo(() => {
    const points = series.flatMap((s) => s.points);
    if (points.length === 0) return null;
    const x = d3
      .scaleLinear()
      .domain([d3.min(points, (p) => p[0]) ?? 0, d3.max(points, (p) => p[0]) ?? 1])
      .range([PAD.left, Math.max(width - PAD.right, 200)]);
    const y = d3
      .scaleLinear()
      .domain([0, d3.max(points, (p) => p[1]) ?? 1])
      .nice()
      .range([HEIGHT - PAD.bottom, PAD.top]);
    const line = d3
      .line<[number, number]>()
      .curve(d3.curveMonotoneX)
      .x((p) => x(p[0]))
      .y((p) => y(p[1]));
    return {
      x,
      y,
      lines: series.map((s, i) => ({
        series: s,
        stroke: SERIES[i % SERIES.length],
        path: line(s.points) ?? "",
      })),
    };
  }, [series, width]);

  if (!model) return null;

  const readTs = hoverX == null ? null : model.x.invert(hoverX);
  const valueAt = (points: [number, number][], ts: number): number | null => {
    const before = points.filter((p) => p[0] <= ts);
    return before.length ? before[before.length - 1][1] : null;
  };

  return (
    <div>
      <div ref={wrapRef} className="relative">
        <svg
          width="100%"
          height={HEIGHT}
          onMouseMove={(e) => {
            const rect = e.currentTarget.getBoundingClientRect();
            setHoverX(e.clientX - rect.left);
          }}
          onMouseLeave={() => setHoverX(null)}
        >
          {model.y.ticks(5).map((tick) => (
            <g key={tick}>
              <line
                x1={PAD.left}
                x2={width - PAD.right}
                y1={model.y(tick)}
                y2={model.y(tick)}
                stroke={color.hairline}
              />
              <text
                x={PAD.left - 8}
                y={model.y(tick) + 4}
                textAnchor="end"
                fill={color.ink3}
                fontSize={11}
                className="tnum"
              >
                {shortValue(tick)}
              </text>
            </g>
          ))}

          {model.x.ticks(6).map((tick) => (
            <text
              key={tick}
              x={model.x(tick)}
              y={HEIGHT - 6}
              textAnchor="middle"
              fill={color.ink3}
              fontSize={11}
              className="tnum"
            >
              {new Date(tick).toISOString().slice(11, 16)}
            </text>
          ))}

          {model.lines.map((entry) => (
            <path
              key={entry.series.service}
              d={entry.path}
              fill="none"
              stroke={entry.stroke}
              strokeWidth={1.75}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          ))}

          {readTs != null && (
            <>
              <line
                x1={hoverX ?? 0}
                x2={hoverX ?? 0}
                y1={PAD.top}
                y2={HEIGHT - PAD.bottom}
                stroke={color.brand}
                strokeWidth={1}
              />
              {model.lines.map((entry) => {
                const value = valueAt(entry.series.points, readTs);
                return value == null ? null : (
                  <circle
                    key={entry.series.service}
                    cx={model.x(readTs)}
                    cy={model.y(value)}
                    r={3.5}
                    fill={color.surface}
                    stroke={entry.stroke}
                    strokeWidth={2}
                  />
                );
              })}
            </>
          )}
        </svg>
      </div>

      <div className="mt-3 flex flex-wrap items-center gap-x-5 gap-y-2">
        {model.lines.map((entry) => {
          const value = readTs == null ? null : valueAt(entry.series.points, readTs);
          return (
            <span
              key={entry.series.service}
              className="inline-flex items-center gap-2 text-[12.5px] text-ink-2"
            >
              <svg width="16" height="8" aria-hidden>
                <line
                  x1="0"
                  y1="4"
                  x2="16"
                  y2="4"
                  stroke={entry.stroke}
                  strokeWidth="2.5"
                  strokeLinecap="round"
                />
              </svg>
              {entry.series.service}
              {value != null && <span className="tnum text-ink">{shortValue(value)}</span>}
            </span>
          );
        })}
      </div>
    </div>
  );
}
