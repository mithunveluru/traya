import { useState, type ReactNode } from "react";
import { ChevronRight } from "lucide-react";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui";

/**
 * A collapsible cluster of destinations. Open state persists, but an active
 * child always wins — deep-linking into a collapsed group must not hide the
 * page you just landed on.
 */
export default function NavGroup({
  title,
  storageKey,
  hasActiveChild,
  children,
}: {
  title: string;
  storageKey: string;
  hasActiveChild: boolean;
  children: ReactNode;
}) {
  const [expanded, setExpanded] = useState(() => localStorage.getItem(storageKey) !== "closed");
  const open = expanded || hasActiveChild;

  return (
    <Collapsible
      open={open}
      onOpenChange={(next) => {
        localStorage.setItem(storageKey, next ? "open" : "closed");
        setExpanded(next);
      }}
      className="mb-1"
    >
      <CollapsibleTrigger className="group flex h-8 w-full items-center gap-1.5 rounded-[var(--radius-control)] px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3 transition-colors hover:text-ink-2">
        {title}
        <ChevronRight
          size={12}
          className="transition-transform duration-200 group-data-[state=open]:rotate-90"
        />
      </CollapsibleTrigger>
      <CollapsibleContent className="collapsible-content overflow-hidden">
        <div className="flex flex-col gap-0.5 pt-0.5">{children}</div>
      </CollapsibleContent>
    </Collapsible>
  );
}
