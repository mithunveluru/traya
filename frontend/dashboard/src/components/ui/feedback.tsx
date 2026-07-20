import type { ReactNode } from "react";
import { AlertTriangle } from "lucide-react";
import { Card } from "./display";

/* ── Skeletons ───────────────────────────────────────────────
   Loading states mirror the shape of the content that replaces them,
   so the layout never jumps. Spinners are a last resort. */

export function Skeleton({ className = "" }: { className?: string }) {
  return <div className={`skeleton rounded-md ${className}`} />;
}

export function TableSkeleton({ rows = 5, cols = 4 }: { rows?: number; cols?: number }) {
  return (
    <Card className="overflow-hidden">
      <div className="border-b border-hairline bg-sunken/60 px-4 py-2.5">
        <Skeleton className="h-3 w-24" />
      </div>
      <div className="divide-y divide-hairline">
        {Array.from({ length: rows }).map((_, r) => (
          <div key={r} className="flex items-center gap-4 px-4 py-3.5">
            {Array.from({ length: cols }).map((_, c) => (
              <Skeleton
                key={c}
                className="h-3.5"
                // varied widths read as content, not as a progress bar
                {...{ style: { width: [120, 220, 90, 150][c % 4] } }}
              />
            ))}
          </div>
        ))}
      </div>
    </Card>
  );
}

export function CardSkeleton({ height = 120 }: { height?: number }) {
  return <Skeleton className="w-full rounded-[var(--radius-card)]" {...{ style: { height } }} />;
}

/* ── Empty & error ───────────────────────────────────────────
   Every empty state names the next action rather than the absence. */

export function EmptyState({
  icon,
  title,
  description,
  action,
}: {
  icon?: ReactNode;
  title: string;
  description: ReactNode;
  action?: ReactNode;
}) {
  return (
    <Card className="flex flex-col items-center px-6 py-14 text-center">
      {icon && (
        <div className="mb-4 flex h-11 w-11 items-center justify-center rounded-full bg-sunken text-ink-3">
          {icon}
        </div>
      )}
      <h3 className="text-[15px] font-medium text-ink">{title}</h3>
      <p className="mt-1.5 max-w-md text-sm leading-relaxed text-ink-2">{description}</p>
      {action && <div className="mt-5">{action}</div>}
    </Card>
  );
}

export function ErrorState({ children }: { children: ReactNode }) {
  return (
    <Card accent="crit" className="flex items-start gap-3 px-5 py-4">
      <AlertTriangle size={17} className="mt-0.5 shrink-0 text-crit" />
      <div>
        <div className="text-sm font-medium text-ink">Couldn’t load this view</div>
        <p className="mt-0.5 font-mono text-[12px] leading-relaxed text-ink-2">{children}</p>
      </div>
    </Card>
  );
}
