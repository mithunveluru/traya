import { useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import {
  Activity,
  CornerDownLeft,
  GitCommitHorizontal,
  LayoutDashboard,
  LineChart,
  ScrollText,
  Search,
  Server,
  Settings as SettingsIcon,
  Share2,
  Waypoints,
} from "lucide-react";
import type { LucideIcon } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { api } from "../api";
import { qk } from "../lib/queryClient";
import { Dialog, DialogContent, DialogTitle, Kbd } from "./ui";
import { Severity } from "./ui/display";
import { useFavourites } from "../lib/prefs";

type Item = {
  id: string;
  label: string;
  hint?: string;
  group: "Incidents" | "Services" | "Navigate";
  severity?: string;
  go: string;
  icon?: LucideIcon;
};

/** Every destination in the product — the palette is the complete index, not a subset. */
const ROUTES: { label: string; go: string; icon: LucideIcon }[] = [
  { label: "Overview", go: "/", icon: LayoutDashboard },
  { label: "Incidents", go: "/incidents", icon: Activity },
  { label: "Services", go: "/services", icon: Server },
  { label: "Dependencies", go: "/dependencies", icon: Share2 },
  { label: "Metrics", go: "/metrics", icon: LineChart },
  { label: "Traces", go: "/traces", icon: Waypoints },
  { label: "Logs", go: "/logs", icon: ScrollText },
  { label: "Deployments", go: "/deployments", icon: GitCommitHorizontal },
  { label: "Settings", go: "/settings", icon: SettingsIcon },
];

/** ⌘K: one search across incidents, services and navigation. Keyboard first. */
export default function CommandPalette({ open, onClose }: { open: boolean; onClose: () => void }) {
  const navigate = useNavigate();
  const [query, setQuery] = useState("");
  const [cursor, setCursor] = useState(0);
  const { ids: favouriteIds } = useFavourites();
  const inputRef = useRef<HTMLInputElement>(null);

  // the sidebar already holds these; opening the palette reads the cache
  // rather than issuing the same two requests again
  const { data: incidents = [] } = useQuery({
    queryKey: qk.incidents,
    queryFn: () => api.incidents().then((r) => r.data),
    enabled: open,
  });
  const { data: services = [] } = useQuery({
    queryKey: qk.services,
    queryFn: () => api.services().then((r) => r.data),
    enabled: open,
  });

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setCursor(0);
  }, [open]);

  const items = useMemo<Item[]>(() => {
    const all: Item[] = [
      ...ROUTES.map<Item>((r) => ({
        id: `nav-${r.go}`,
        label: r.label,
        group: "Navigate",
        go: r.go,
        icon: r.icon,
      })),
      // pinned first — the investigations you marked are the ones you return to
      ...[...incidents]
        .sort((a, b) => Number(favouriteIds.includes(b.id)) - Number(favouriteIds.includes(a.id)))
        .map<Item>((i) => ({
          id: i.id,
          label: i.title,
          hint: i.status,
          group: "Incidents",
          severity: i.severity,
          go: `/incidents/${i.id}`,
        })),
      ...services.map<Item>((s) => ({
        id: s.id,
        label: s.name,
        hint: s.status,
        group: "Services",
        go: "/services",
      })),
    ];
    const term = query.trim().toLowerCase();
    return term
      ? all.filter(
          (i) => i.label.toLowerCase().includes(term) || i.group.toLowerCase().includes(term),
        )
      : all;
  }, [incidents, services, query, favouriteIds]);

  useEffect(() => setCursor(0), [query]);

  const run = (item: Item) => {
    navigate(item.go);
    onClose();
  };

  const onKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      setCursor((c) => Math.min(c + 1, items.length - 1));
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      setCursor((c) => Math.max(c - 1, 0));
    } else if (e.key === "Enter" && items[cursor]) {
      e.preventDefault();
      run(items[cursor]);
    }
  };

  const groups: Item["group"][] = ["Incidents", "Services", "Navigate"];
  let index = -1;

  return (
    <Dialog open={open} onOpenChange={(next) => !next && onClose()}>
      <DialogContent
        aria-label="Command palette"
        // the list is keyboard-driven from the input; let it keep focus
        onOpenAutoFocus={(e) => {
          e.preventDefault();
          inputRef.current?.focus();
        }}
      >
        <DialogTitle className="sr-only">Search incidents, services and pages</DialogTitle>
        <div className="flex items-center gap-2.5 border-b border-hairline px-4">
          <Search size={16} className="shrink-0 text-ink-3" />
          <input
            id="palette-input"
            ref={inputRef}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            onKeyDown={onKeyDown}
            placeholder="Search incidents, services…"
            className="h-12 w-full bg-transparent text-[15px] text-ink outline-none placeholder:text-ink-3"
          />
          <Kbd>esc</Kbd>
        </div>

        <div className="max-h-[54vh] overflow-y-auto p-2">
          {items.length === 0 && (
            <p className="px-3 py-8 text-center text-sm text-ink-2">
              Nothing matches “{query}”. Try a service name or an incident title.
            </p>
          )}
          {groups.map((group) => {
            const inGroup = items.filter((i) => i.group === group);
            if (inGroup.length === 0) return null;
            return (
              <div key={group} className="mb-1.5">
                <div className="px-2.5 py-1 text-[11px] font-medium uppercase tracking-wider text-ink-3">
                  {group}
                </div>
                {inGroup.map((item) => {
                  index += 1;
                  const active = index === cursor;
                  const Icon = item.icon ?? (item.group === "Incidents" ? Activity : Server);
                  return (
                    <button
                      key={item.id}
                      onMouseEnter={() => setCursor(items.indexOf(item))}
                      onClick={() => run(item)}
                      className={`flex w-full items-center gap-2.5 rounded-[var(--radius-control)] px-2.5 py-2 text-left text-sm transition-colors ${
                        active ? "bg-brand-wash text-ink" : "text-ink-2 hover:bg-sunken"
                      }`}
                    >
                      <Icon size={14} className={active ? "text-brand" : "text-ink-3"} />
                      <span className="truncate">{item.label}</span>
                      {item.severity && <Severity level={item.severity} dense />}
                      {item.hint && !item.severity && (
                        <span className="ml-auto text-[12px] capitalize text-ink-3">
                          {item.hint}
                        </span>
                      )}
                      {active && (
                        <CornerDownLeft size={13} className="ml-auto shrink-0 text-ink-3" />
                      )}
                    </button>
                  );
                })}
              </div>
            );
          })}
        </div>
      </DialogContent>
    </Dialog>
  );
}
