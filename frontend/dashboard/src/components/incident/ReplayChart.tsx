import { useEffect, useMemo, useRef, useState } from "react";
import * as d3 from "d3";
import { Pause, Play, RotateCcw } from "lucide-react";
import type { Replay as ReplayData } from "../../api";
import { Button, Card } from "../ui";
import { ChartSummary } from "../ui/chart-a11y";
import { shortValue } from "../../lib/format";
import { color, SERIES } from "../../lib/theme";

const LANE = 78;
const PAD = { left: 12, right: 172, top: 10 };

/**
 * Replay: every signal on one clock, so "what moved first" is answerable by
 * eye. Smooth curves with a soft area fill, a crosshair that reads all lanes
 * at once, deployment/incident markers that fill in as the playhead passes,
 * and a legend that isolates a series on click.
 */
export default function ReplayChart({ replay }: { replay: ReplayData }) {
  const [cursor, setCursor] = useState(0); // 0..1 playback position
  const [playing, setPlaying] = useState(false);
  const [hoverX, setHoverX] = useState<number | null>(null);
  const [hidden, setHidden] = useState<Set<string>>(new Set());
  const wrapRef = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(880);

  useEffect(() => {
    if (!wrapRef.current) return;
    const observer = new ResizeObserver(([entry]) => setWidth(entry.contentRect.width));
    observer.observe(wrapRef.current);
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    if (!playing) return;
    const id = window.setInterval(
      () =>
        setCursor((c) => {
          if (c >= 1) {
            setPlaying(false);
            return 1;
          }
          return Math.min(1, c + 0.005);
        }),
      40,
    );
    return () => window.clearInterval(id);
  }, [playing]);

  const visible = replay.series.filter((s) => !hidden.has(`${s.service}|${s.name}`));

  const model = useMemo(() => {
    if (replay.series.length === 0) return null;
    const times = replay.series.flatMap((s) => s.points.map((p) => p[0]));
    const events = replay.events.map((e) => Date.parse(e.ts));
    const domain: [number, number] = [Math.min(...times, ...events), Math.max(...times, ...events)];
    const x = d3
      .scaleLinear()
      .domain(domain)
      .range([PAD.left, Math.max(width - PAD.right, 240)]);
    const lanes = visible.map((series, i) => {
      const y = d3
        .scaleLinear()
        .domain([0, d3.max(series.points, (p) => p[1]) || 1])
        .nice()
        .range([LANE - 22, PAD.top]);
      const line = d3
        .line<[number, number]>()
        .curve(d3.curveMonotoneX)
        .x((p) => x(p[0]))
        .y((p) => y(p[1]));
      const area = d3
        .area<[number, number]>()
        .curve(d3.curveMonotoneX)
        .x((p) => x(p[0]))
        .y0(LANE - 22)
        .y1((p) => y(p[1]));
      return {
        series,
        stroke: SERIES[i % SERIES.length],
        path: line(series.points) ?? "",
        fill: area(series.points) ?? "",
        y,
      };
    });
    return { x, lanes, domain };
  }, [replay, visible, width]);

  if (!model) return null;

  const span = model.domain[1] - model.domain[0];
  const cursorTs = model.domain[0] + cursor * span;
  const readTs = hoverX != null ? model.x.invert(hoverX) : cursorTs;
  const height = Math.max(model.lanes.length, 1) * LANE + 34;

  const valueAt = (points: [number, number][], ts: number): number | null => {
    const before = points.filter((p) => p[0] <= ts);
    return before.length ? before[before.length - 1][1] : null;
  };

  const toggle = (key: string) =>
    setHidden((h) => {
      const next = new Set(h);
      next.has(key) ? next.delete(key) : next.add(key);
      return next;
    });

  return (
    <div className="flex flex-col gap-4">
      <Card className="p-4">
        <div className="mb-3 flex flex-wrap items-center gap-3">
          <Button
            variant="primary"
            size="sm"
            onClick={() => {
              if (cursor >= 1) setCursor(0);
              setPlaying((p) => !p);
            }}
          >
            {playing ? <Pause size={14} /> : <Play size={14} />}
            {playing ? "Pause" : "Play"}
          </Button>
          <Button
            size="sm"
            onClick={() => {
              setPlaying(false);
              setCursor(0);
            }}
          >
            <RotateCcw size={14} />
            Restart
          </Button>
          <div className="ml-auto font-mono text-[13px] text-ink tnum">
            {new Date(readTs).toISOString().slice(11, 19)}Z
          </div>
        </div>

        <input
          type="range"
          min={0}
          max={1000}
          value={cursor * 1000}
          onChange={(e) => {
            setPlaying(false);
            setCursor(Number(e.target.value) / 1000);
          }}
          className="mb-3 w-full accent-[var(--color-brand)]"
          aria-label="Replay position"
        />

        <ChartSummary
          caption="Signals recorded around the incident onset"
          series={replay.series.map((s) => ({
            label: `${s.service} ${s.name}`,
            points: s.points,
          }))}
        />

        <div ref={wrapRef} className="relative">
          <svg
            width="100%"
            height={height}
            aria-hidden
            onMouseMove={(e) => {
              const rect = e.currentTarget.getBoundingClientRect();
              setHoverX(e.clientX - rect.left);
            }}
            onMouseLeave={() => setHoverX(null)}
          >
            <defs>
              {model.lanes.map((lane, i) => (
                <linearGradient key={i} id={`fill-${i}`} x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor={lane.stroke} stopOpacity="0.16" />
                  <stop offset="100%" stopColor={lane.stroke} stopOpacity="0" />
                </linearGradient>
              ))}
            </defs>

            {model.lanes.map((lane, i) => {
              const value = valueAt(lane.series.points, readTs);
              return (
                <g key={i} transform={`translate(0, ${i * LANE})`}>
                  <line
                    x1={PAD.left}
                    x2={width - PAD.right}
                    y1={LANE - 22}
                    y2={LANE - 22}
                    stroke={color.hairline}
                  />
                  <path d={lane.fill} fill={`url(#fill-${i})`} />
                  <path
                    d={lane.path}
                    fill="none"
                    stroke={lane.stroke}
                    strokeWidth={1.75}
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                  {value != null && (
                    <circle
                      cx={model.x(readTs)}
                      cy={lane.y(value)}
                      r={3.5}
                      fill={color.surface}
                      stroke={lane.stroke}
                      strokeWidth={2}
                    />
                  )}
                  <text x={width - PAD.right + 14} y={20} fill={color.ink3} fontSize={11}>
                    {lane.series.service}
                  </text>
                  <text x={width - PAD.right + 14} y={35} fill={color.ink2} fontSize={12}>
                    {lane.series.name.length > 22
                      ? `${lane.series.name.slice(0, 21)}…`
                      : lane.series.name}
                  </text>
                  <text
                    x={width - PAD.right + 14}
                    y={53}
                    fill={lane.stroke}
                    fontSize={14}
                    fontWeight={600}
                    className="tnum"
                  >
                    {value == null ? "—" : shortValue(value)}
                  </text>
                </g>
              );
            })}

            {replay.events.map((event) => {
              const ex = model.x(Date.parse(event.ts));
              const passed = Date.parse(event.ts) <= cursorTs;
              const stroke = passed ? color.crit : color.hairlineStrong;
              return (
                <g key={event.seq} opacity={passed ? 1 : 0.55}>
                  <line
                    x1={ex}
                    x2={ex}
                    y1={0}
                    y2={height - 26}
                    stroke={stroke}
                    strokeDasharray="3 3"
                  />
                  <circle cx={ex} cy={height - 26} r={3} fill={stroke} />
                  <text x={ex + 5} y={height - 8} fill={stroke} fontSize={10}>
                    {event.type}
                  </text>
                </g>
              );
            })}

            {/* playhead */}
            <line
              x1={model.x(cursorTs)}
              x2={model.x(cursorTs)}
              y1={0}
              y2={height - 26}
              stroke={color.ink}
              strokeWidth={1.25}
            />
            {/* hover crosshair reads every lane at once */}
            {hoverX != null && (
              <line
                x1={hoverX}
                x2={hoverX}
                y1={0}
                y2={height - 26}
                stroke={color.brand}
                strokeWidth={1}
              />
            )}
          </svg>
        </div>
      </Card>

      {/* Legend doubles as series isolation — a line swatch and a label, the
          way a plotting library labels its own series. */}
      <div className="flex flex-wrap items-center gap-x-5 gap-y-2 px-1">
        {replay.series.map((series, i) => {
          const key = `${series.service}|${series.name}`;
          const off = hidden.has(key);
          return (
            <button
              key={key}
              onClick={() => toggle(key)}
              aria-pressed={!off}
              className={`group inline-flex items-center gap-2 text-[12.5px] transition-opacity ${
                off ? "opacity-40 hover:opacity-70" : "opacity-100"
              }`}
            >
              <svg width="16" height="8" aria-hidden>
                <line
                  x1="0"
                  y1="4"
                  x2="16"
                  y2="4"
                  stroke={off ? color.ink3 : SERIES[i % SERIES.length]}
                  strokeWidth="2.5"
                  strokeLinecap="round"
                  strokeDasharray={off ? "3 3" : undefined}
                />
              </svg>
              <span className={off ? "text-ink-3 line-through" : "text-ink-2 group-hover:text-ink"}>
                {series.service} · {series.name}
              </span>
            </button>
          );
        })}
      </div>
    </div>
  );
}
