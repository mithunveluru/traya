import { useState } from "react";
import { Check, Copy, Download } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { api } from "../../api";
import { Button, Card, CardSkeleton, ErrorState } from "../ui";

/**
 * The generated postmortem, shown as its Markdown source.
 *
 * <p>Deliberately not rendered: this document's job is to leave Traya and land
 * in a doc, a ticket or a Slack thread, so the source is the useful artifact
 * and a renderer would be one more thing to maintain for a worse outcome.
 */
export default function Postmortem({ incidentId }: { incidentId: string }) {
  const [copied, setCopied] = useState(false);
  const { data: markdown, error } = useQuery({
    queryKey: ["postmortem", incidentId],
    queryFn: () => api.postmortem(incidentId),
  });

  const copy = () => {
    if (!markdown) return;
    navigator.clipboard.writeText(markdown).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    });
  };

  const download = () => {
    if (!markdown) return;
    const url = URL.createObjectURL(new Blob([markdown], { type: "text/markdown" }));
    const link = document.createElement("a");
    link.href = url;
    link.download = `${incidentId}-postmortem.md`;
    link.click();
    URL.revokeObjectURL(url);
  };

  if (error) return <ErrorState>{String(error)}</ErrorState>;
  if (!markdown) return <CardSkeleton height={420} />;

  return (
    <Card className="overflow-hidden">
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-hairline bg-sunken/60 px-5 py-3">
        <p className="text-[13px] text-ink-2">
          Assembled from the timeline, evidence, deploys and notes this incident already carries.
        </p>
        <div className="flex items-center gap-2">
          <Button size="sm" onClick={copy}>
            {copied ? <Check size={14} /> : <Copy size={14} />}
            {copied ? "Copied" : "Copy"}
          </Button>
          <Button size="sm" onClick={download}>
            <Download size={14} />
            Download
          </Button>
        </div>
      </div>
      <pre className="max-h-[70vh] overflow-auto px-5 py-4 font-mono text-[12.5px] leading-relaxed text-ink">
        {markdown}
      </pre>
    </Card>
  );
}
