import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useParams } from "react-router-dom";
import * as d3 from "d3";
import { api, type Replay as ReplayData } from "../api";
import { Button, Empty, ErrorNote, Loading, Panel } from "../components/ui";
import { shortValue } from "../lib/format";
import { color } from "../lib/theme";

const LANE_HEIGHT = 60;
const MARGIN = { left: 8, right: 210 };

/**
 * The one D3 view: every signal on a single shared clock with a scrubber, so
 * "what moved first" is answerable by eye. One accent series, muted grid,
 * event markers that fill in as the cursor passes them.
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
      api
        .replay(id)
        .then(setReplay)
        .catch((e) => setError(String(e)));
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
    if (!playing) return;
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
    if (!replay || replay.series.length === 0) return null;
    const allTs = replay.series.flatMap((series) => series.points.map((point) => point[0]));
    const eventTs = replay.events.map((event) => Date.parse(event.ts));
    const domain: [number, number] = [Math.min(...allTs, ...eventTs), Math.max(...allTs, ...eventTs)];
    const x = d3
      .scaleLinear()
      .domain(domain)
      .range([MARGIN.left, Math.max(width - MARGIN.right, 200)]);
    const lanes = replay.series.map((series) => {
      const y = d3
        .scaleLinear()
        .domain([0, d3.max(series.points, (point) => point[1]) || 1])
        .range([LANE_HEIGHT - 12, 10]);
      const line = d3
        .line<[number, number]>()
        .x((point) => x(point[0]))
        .y((point) => y(point[1]));
      return { series, path: line(series.points) ?? "", y };
    });
    return { x, lanes, domain };
  }, [replay, width]);

  if (error) return <ErrorNote>{error}</ErrorNote>;
  if (!replay) return <Loading what="replay" />;
  if (!model) return <Empty>No telemetry recorded in this incident’s window.</Empty>;

  const cursorTs = model.domain[0] + cursor * (model.domain[1] - model.domain[0]);
  const cursorX = model.x(cursorTs);
  const totalHeight = model.lanes.length * LANE_HEIGHT + 28;

  const valueAt = (points: [number, number][]): number | null => {
    const before = points.filter((point) => point[0] <= cursorTs);
    return before.length > 0 ? before[before.length - 1][1] : null;
  };

  return (
    <div className="enter flex flex-col gap-4">
      <header>
        <Link to={`/incidents/${id}`} className="text-sm text-slate-500 hover:text-slate-900">
          ← Incident
        </Link>
        <div className="mt-2 flex items-center gap-4">
          <h1 className="text-lg font-semibold text-slate-900">Timeline replay</h1>
          <span className="ml-auto text-sm text-slate-500 tnum">
            {new Date(cursorTs).toISOString().slice(11, 19)}Z
          </span>
          <Button
            variant="primary"
            onClick={() => {
              if (cursor >= 1) setCursor(0);
              setPlaying((v) => !v);
            }}
          >
            {playing ? "Pause" : "Play"}
          </Button>
        </div>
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
        className="w-full accent-indigo-600"
        aria-label="Replay position"
      />

      <Panel className="p-2">
        <svg ref={svgRef} width="100%" height={totalHeight}>
          {model.lanes.map((lane, index) => {
            const value = valueAt(lane.series.points);
            return (
              <g key={index} transform={`translate(0, ${index * LANE_HEIGHT})`}>
                <line
                  x1={MARGIN.left}
                  x2={width - MARGIN.right}
                  y1={LANE_HEIGHT - 12}
                  y2={LANE_HEIGHT - 12}
                  stroke={color.border}
                />
                <path d={lane.path} fill="none" stroke={color.accent} strokeWidth={1.5} />
                <text x={width - MARGIN.right + 12} y={LANE_HEIGHT / 2 - 6} fill={color.muted} fontSize={11}>
                  {lane.series.service} · {lane.series.name}
                </text>
                <text
                  x={width - MARGIN.right + 12}
                  y={LANE_HEIGHT / 2 + 10}
                  fill={color.ink}
                  fontSize={12}
                  className="tnum"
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
                  y2={totalHeight - 22}
                  stroke={passed ? color.critical : color.border}
                  strokeDasharray="3"
                />
                <text
                  x={eventX + 4}
                  y={totalHeight - 8}
                  fill={passed ? color.critical : color.faint}
                  fontSize={10}
                >
                  {event.type}
                </text>
              </g>
            );
          })}
          <line x1={cursorX} x2={cursorX} y1={0} y2={totalHeight - 22} stroke={color.ink} strokeWidth={1} />
        </svg>
      </Panel>

      <p className="text-xs text-slate-500">
        {replay.series.length} signals on one clock · markers turn red as the cursor passes them.
      </p>
    </div>
  );
}
