import { useState } from "react";
import { scaleLinear } from "@visx/scale";
import { LinePath } from "@visx/shape";
import { Group } from "@visx/group";
import { AxisBottom, AxisLeft } from "@visx/axis";
import { GridRows } from "@visx/grid";
import { ParentSize } from "@visx/responsive";
import { curveMonotoneX } from "@visx/curve";
import type { ReplaySeries } from "../../api";
import { ChartSummary } from "../ui/chart-a11y";
import { shortValue } from "../../lib/format";
import { color, SERIES } from "../../lib/theme";

const PAD = { left: 52, right: 16, top: 12, bottom: 28 };
const HEIGHT = 300;

/**
 * Multi-series line chart on one shared axis. Every series here is the same
 * metric from a different service, so they share a scale — unlike the replay
 * lanes, where each signal has its own unit and gets its own axis.
 *
 * visx owns the scales, axes and grid; the crosshair is ours because it reads
 * every series at one instant, which no off-the-shelf tooltip does.
 */
export default function MetricChart({ series }: { series: ReplaySeries[] }) {
  const points = series.flatMap((s) => s.points);
  if (points.length === 0) return null;

  return (
    <figure className="m-0">
      <ChartSummary
        caption="Metric values by service over the selected window"
        series={series.map((s) => ({ label: s.service, points: s.points }))}
      />
      <ParentSize className="relative">
        {({ width }) => (width > 0 ? <Plot series={series} width={width} /> : null)}
      </ParentSize>
    </figure>
  );
}

function Plot({ series, width }: { series: ReplaySeries[]; width: number }) {
  const [hoverX, setHoverX] = useState<number | null>(null);
  const points = series.flatMap((s) => s.points);

  const xScale = scaleLinear<number>({
    domain: [Math.min(...points.map((p) => p[0])), Math.max(...points.map((p) => p[0]))],
    range: [PAD.left, Math.max(width - PAD.right, 200)],
  });
  const yScale = scaleLinear<number>({
    domain: [0, Math.max(...points.map((p) => p[1]), 1)],
    range: [HEIGHT - PAD.bottom, PAD.top],
    nice: true,
  });

  const readTs = hoverX == null ? null : xScale.invert(hoverX);
  const valueAt = (pts: [number, number][], ts: number): number | null => {
    const before = pts.filter((p) => p[0] <= ts);
    return before.length ? before[before.length - 1][1] : null;
  };

  return (
    <div>
      <svg
        width="100%"
        height={HEIGHT}
        aria-hidden
        onMouseMove={(e) => {
          const rect = e.currentTarget.getBoundingClientRect();
          setHoverX(e.clientX - rect.left);
        }}
        onMouseLeave={() => setHoverX(null)}
      >
        <GridRows
          scale={yScale}
          left={PAD.left}
          width={Math.max(width - PAD.right - PAD.left, 160)}
          numTicks={5}
          stroke={color.hairline}
        />
        <AxisLeft
          scale={yScale}
          left={PAD.left}
          numTicks={5}
          hideAxisLine
          hideTicks
          tickFormat={(v) => shortValue(Number(v))}
          tickLabelProps={() => ({
            fill: color.ink3,
            fontSize: 11,
            textAnchor: "end",
            dx: -8,
            dy: 4,
          })}
        />
        <AxisBottom
          scale={xScale}
          top={HEIGHT - PAD.bottom}
          numTicks={6}
          hideAxisLine
          hideTicks
          tickFormat={(v) => new Date(Number(v)).toISOString().slice(11, 16)}
          tickLabelProps={() => ({ fill: color.ink3, fontSize: 11, textAnchor: "middle" })}
        />

        <Group>
          {series.map((s, i) => (
            <LinePath<[number, number]>
              key={s.service}
              data={s.points}
              x={(p) => xScale(p[0])}
              y={(p) => yScale(p[1])}
              curve={curveMonotoneX}
              stroke={SERIES[i % SERIES.length]}
              strokeWidth={1.75}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          ))}
        </Group>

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
            {series.map((s, i) => {
              const value = valueAt(s.points, readTs);
              return value == null ? null : (
                <circle
                  key={s.service}
                  cx={xScale(readTs)}
                  cy={yScale(value)}
                  r={3.5}
                  fill={color.surface}
                  stroke={SERIES[i % SERIES.length]}
                  strokeWidth={2}
                />
              );
            })}
          </>
        )}
      </svg>

      <figcaption className="mt-3 flex flex-wrap items-center gap-x-5 gap-y-2">
        {series.map((s, i) => {
          const value = readTs == null ? null : valueAt(s.points, readTs);
          return (
            <span
              key={s.service}
              className="inline-flex items-center gap-2 text-[12.5px] text-ink-2"
            >
              <svg width="16" height="8" aria-hidden>
                <line
                  x1="0"
                  y1="4"
                  x2="16"
                  y2="4"
                  stroke={SERIES[i % SERIES.length]}
                  strokeWidth="2.5"
                  strokeLinecap="round"
                />
              </svg>
              {s.service}
              {value != null && <span className="tnum text-ink">{shortValue(value)}</span>}
            </span>
          );
        })}
      </figcaption>
    </div>
  );
}
