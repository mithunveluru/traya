import { useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { Activity, CornerDownLeft, LayoutDashboard, Search, Server, Share2 } from "lucide-react";
import { api, type IncidentSummary, type ServiceInfo } from "../api";
import { Dialog, Kbd } from "./ui";
import { Severity } from "./ui/display";

type Item = {
  id: string;
  label: string;
  hint?: string;
  group: "Incidents" | "Services" | "Navigate";
  severity?: string;
  go: string;
};

/** ⌘K: one search across incidents, services and navigation. Keyboard first. */
export default function CommandPalette({ open, onClose }: { open: boolean; onClose: () => void }) {
  const navigate = useNavigate();
  const [query, setQuery] = useState("");
  const [cursor, setCursor] = useState(0);
  const [incidents, setIncidents] = useState<IncidentSummary[]>([]);
  const [services, setServices] = useState<ServiceInfo[]>([]);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setCursor(0);
    inputRef.current?.focus();
    api
      .incidents()
      .then((r) => setIncidents(r.data))
      .catch(() => {});
    api
      .services()
      .then((r) => setServices(r.data))
      .catch(() => {});
  }, [open]);

  const items = useMemo<Item[]>(() => {
    const all: Item[] = [
      { id: "nav-dash", label: "Dashboard", group: "Navigate", go: "/" },
      { id: "nav-inc", label: "Incidents", group: "Navigate", go: "/incidents" },
      { id: "nav-svc", label: "Services", group: "Navigate", go: "/services" },
      { id: "nav-dep", label: "Dependencies", group: "Navigate", go: "/dependencies" },
      ...incidents.map<Item>((i) => ({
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
  }, [incidents, services, query]);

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
    <Dialog open={open} onClose={onClose} labelledBy="palette-input">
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
                const Icon =
                  item.group === "Incidents"
                    ? Activity
                    : item.group === "Services"
                      ? Server
                      : item.label === "Dependencies"
                        ? Share2
                        : LayoutDashboard;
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
                      <span className="ml-auto text-[12px] capitalize text-ink-3">{item.hint}</span>
                    )}
                    {active && <CornerDownLeft size={13} className="ml-auto shrink-0 text-ink-3" />}
                  </button>
                );
              })}
            </div>
          );
        })}
      </div>
    </Dialog>
  );
}
