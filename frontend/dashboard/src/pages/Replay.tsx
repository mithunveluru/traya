import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useParams } from "react-router-dom";
import * as d3 from "d3";
import { api, type Replay as ReplayData } from "../api";
import { shortValue } from "../lib/format";

const LANE_HEIGHT = 64;
const MARGIN = { left: 8, right: 200 };

/**
 * The D3 piece (and only D3 piece, per architecture): synchronized
 * multi-lane replay — one shared clock, one scrubber, every signal aligned.
 */
export default function Replay() {
  const { id } = useParams<{ id: string }>();
  const [replay, setReplay] = useState<ReplayData | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [cursor, setCursor] = useState(0); // 0..1 through the window
  const [playing, setPlaying] = useState(false);
  const svgRef = useRef<SVGSVGElement>(null);
  const [width, setWidth] = useState(900);

  useEffect(() => {
    if (id) {
      api.replay(id).then(setReplay).catch((e) => setError(String(e)));
    }
  }, [id]);

  useEffect(() => {
    const observer = new ResizeObserver((entries) => setWidth(entries[0].contentRect.width));
    if (svgRef.current?.parentElement) {
      observer.observe(svgRef.current.parentElement);
    }
    return () => observer.disconnect();
  }, [replay]);

  useEffect(() => {
    if (!playing) {
      return;
    }
    const interval = window.setInterval(
      () =>
        setCursor((position) => {
          if (position >= 1) {
            setPlaying(false);
            return 1;
          }
          return Math.min(1, position + 0.004);
        }),
      40,
    );
    return () => window.clearInterval(interval);
  }, [playing]);

  const model = useMemo(() => {
    if (!replay || replay.series.length === 0) {
      return null;
    }
    const allTs = replay.series.flatMap((series) => series.points.map((point) => point[0]));
    const eventTs = replay.events.map((event) => Date.parse(event.ts));
    const domain: [number, number] = [
      Math.min(...allTs, ...eventTs),
      Math.max(...allTs, ...eventTs),
    ];
    const x = d3
      .scaleLinear()
      .domain(domain)
      .range([MARGIN.left, Math.max(width - MARGIN.right, 200)]);
    const lanes = replay.series.map((series) => {
      const y = d3
        .scaleLinear()
        .domain([0, d3.max(series.points, (point) => point[1]) || 1])
        .range([LANE_HEIGHT - 10, 8]);
      const line = d3
        .line<[number, number]>()
        .x((point) => x(point[0]))
        .y((point) => y(point[1]));
      return { series, path: line(series.points) ?? "", y };
    });
    return { x, lanes, domain };
  }, [replay, width]);

  if (error) {
    return <p className="text-sm text-red-400">{error}</p>;
  }
  if (!replay || !model) {
    return <p className="text-sm text-neutral-500">Loading replay…</p>;
  }
  const cursorTs = model.domain[0] + cursor * (model.domain[1] - model.domain[0]);
  const cursorX = model.x(cursorTs);
  const totalHeight = model.lanes.length * LANE_HEIGHT + 30;

  const valueAt = (points: [number, number][]): number | null => {
    const before = points.filter((point) => point[0] <= cursorTs);
    return before.length > 0 ? before[before.length - 1][1] : null;
  };

  return (
    <div className="flex flex-col gap-4">
      <header className="flex items-center gap-4">
        <div>
          <Link to={`/incidents/${id}`} className="text-xs text-neutral-500 hover:underline">
            ← incident
          </Link>
          <h1 className="text-lg font-semibold">Timeline replay</h1>
        </div>
        <button
          className="ml-auto rounded bg-amber-600 px-4 py-1.5 text-sm font-semibold text-neutral-950 hover:bg-amber-500"
          onClick={() => {
            if (cursor >= 1) {
              setCursor(0);
            }
            setPlaying((value) => !value);
          }}
        >
          {playing ? "Pause" : "Play"}
        </button>
        <span className="w-40 text-right text-sm tabular-nums text-neutral-400">
          {new Date(cursorTs).toISOString().slice(11, 19)}Z
        </span>
      </header>

      <input
        type="range"
        min={0}
        max={1000}
        value={cursor * 1000}
        onChange={(e) => {
          setPlaying(false);
          setCursor(Number(e.target.value) / 1000);
        }}
        className="w-full accent-amber-600"
        aria-label="replay scrubber"
      />

      <div className="rounded border border-neutral-800 bg-neutral-900 p-2">
        <svg ref={svgRef} width="100%" height={totalHeight}>
          {model.lanes.map((lane, index) => {
            const value = valueAt(lane.series.points);
            return (
              <g key={index} transform={`translate(0, ${index * LANE_HEIGHT})`}>
                <line
                  x1={MARGIN.left}
                  x2={width - MARGIN.right}
                  y1={LANE_HEIGHT - 10}
                  y2={LANE_HEIGHT - 10}
                  stroke="#262626"
                />
                <path d={lane.path} fill="none" stroke="#d97706" strokeWidth={1.5} />
                <text x={width - MARGIN.right + 10} y={LANE_HEIGHT / 2 - 8} fill="#a3a3a3" fontSize={11}>
                  {lane.series.service} · {lane.series.name}
                </text>
                <text
                  x={width - MARGIN.right + 10}
                  y={LANE_HEIGHT / 2 + 8}
                  fill="#fbbf24"
                  fontSize={12}
                  className="tabular-nums"
                >
                  {value == null ? "—" : shortValue(value)}
                </text>
              </g>
            );
          })}
          {replay.events.map((event) => {
            const eventX = model.x(Date.parse(event.ts));
            const passed = Date.parse(event.ts) <= cursorTs;
            return (
              <g key={event.seq}>
                <line
                  x1={eventX}
                  x2={eventX}
                  y1={0}
                  y2={totalHeight - 24}
                  stroke={passed ? "#ef4444" : "#404040"}
                  strokeDasharray="3"
                />
                <text
                  x={eventX + 3}
                  y={totalHeight - 12}
                  fill={passed ? "#f87171" : "#525252"}
                  fontSize={10}
                >
                  {event.type}
                </text>
              </g>
            );
          })}
          <line x1={cursorX} x2={cursorX} y1={0} y2={totalHeight - 24} stroke="#fbbf24" strokeWidth={1.5} />
        </svg>
      </div>

      <p className="text-xs text-neutral-600">
        {replay.series.length} signals aligned on one clock · event markers turn red as the scrubber
        passes them.
      </p>
    </div>
  );
}
