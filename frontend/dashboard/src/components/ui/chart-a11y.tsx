import { shortValue } from "@/lib/format";

/**
 * The text equivalent of a chart.
 *
 * A line chart's meaning is a set of numbers, so the accessible form is a
 * table of those numbers — not a paragraph describing the shape. The visual
 * SVG is marked `aria-hidden` wherever this is used, so assistive tech reads
 * the data once, from here, rather than crawling a tree of `<path>` elements.
 *
 * Points are summarised rather than enumerated: hundreds of samples read
 * aloud is noise, but min, max and latest per series is the question an
 * engineer is actually asking.
 */
export function ChartSummary({
  caption,
  series,
}: {
  caption: string;
  series: { label: string; points: [number, number][] }[];
}) {
  return (
    <table className="sr-only">
      <caption>{caption}</caption>
      <thead>
        <tr>
          <th scope="col">Series</th>
          <th scope="col">Minimum</th>
          <th scope="col">Maximum</th>
          <th scope="col">Latest</th>
        </tr>
      </thead>
      <tbody>
        {series.map((s) => {
          const values = s.points.map((p) => p[1]);
          if (values.length === 0) {
            return (
              <tr key={s.label}>
                <th scope="row">{s.label}</th>
                <td colSpan={3}>no samples</td>
              </tr>
            );
          }
          return (
            <tr key={s.label}>
              <th scope="row">{s.label}</th>
              <td>{shortValue(Math.min(...values))}</td>
              <td>{shortValue(Math.max(...values))}</td>
              <td>{shortValue(values[values.length - 1])}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}
