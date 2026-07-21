import { NavLink, useNavigate } from "react-router-dom";
import {
  Activity,
  ChevronsLeft,
  ChevronsRight,
  GitCommitHorizontal,
  LayoutDashboard,
  LineChart,
  ScrollText,
  Search,
  Server,
  Settings as SettingsIcon,
  Share2,
  Star,
  Waves,
  Waypoints,
} from "lucide-react";
import type { LucideIcon } from "lucide-react";
import { Kbd } from "./ui";
import { Severity } from "./ui/display";
import { useFavourites, useRecents } from "../lib/prefs";

/**
 * Primary navigation. Grouped by intent — triage first, then the systems you
 * explore — with pinned and recent incidents so the things you were just
 * working on are one click away. Collapses to icons; state persists.
 */

const NAV: {
  group: string;
  items: { to: string; label: string; icon: LucideIcon; end?: boolean }[];
}[] = [
  {
    group: "Monitor",
    items: [
      { to: "/", label: "Dashboard", icon: LayoutDashboard, end: true },
      { to: "/incidents", label: "Incidents", icon: Activity },
    ],
  },
  {
    group: "Explore",
    items: [
      { to: "/services", label: "Services", icon: Server },
      { to: "/dependencies", label: "Dependencies", icon: Share2 },
      { to: "/deployments", label: "Deployments", icon: GitCommitHorizontal },
      { to: "/metrics", label: "Metrics", icon: LineChart },
      { to: "/traces", label: "Traces", icon: Waypoints },
      { to: "/logs", label: "Logs", icon: ScrollText },
    ],
  },
  {
    group: "Workspace",
    items: [{ to: "/settings", label: "Settings", icon: SettingsIcon }],
  },
];

export default function Sidebar({
  collapsed,
  onToggle,
  onOpenSearch,
}: {
  collapsed: boolean;
  onToggle: () => void;
  onOpenSearch: () => void;
}) {
  const navigate = useNavigate();
  const recents = useRecents();
  const { ids: favouriteIds } = useFavourites();
  const favourites = recents.filter((r) => favouriteIds.includes(r.id));

  const item = (isActive: boolean) =>
    `group relative flex h-8 items-center gap-2.5 rounded-[var(--radius-control)] px-2 text-[13px] transition-colors ${
      isActive
        ? "bg-brand-wash font-medium text-brand"
        : "text-ink-2 hover:bg-sunken hover:text-ink"
    }`;

  return (
    <aside
      className={`flex shrink-0 flex-col border-r border-hairline bg-surface transition-[width] duration-200 ${
        collapsed ? "w-[60px]" : "w-[228px]"
      }`}
    >
      <div className="flex h-14 items-center gap-2 px-3">
        <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-ink text-white">
          <Waves size={15} />
        </div>
        {!collapsed && (
          <span className="text-[15px] font-semibold tracking-[-0.01em] text-ink">Traya</span>
        )}
        <button
          onClick={onToggle}
          aria-label={collapsed ? "Expand sidebar" : "Collapse sidebar"}
          className="ml-auto hidden h-7 w-7 items-center justify-center rounded-md text-ink-3 hover:bg-sunken hover:text-ink lg:flex"
        >
          {collapsed ? <ChevronsRight size={15} /> : <ChevronsLeft size={15} />}
        </button>
      </div>

      <div className="px-2.5 pb-2">
        <button
          onClick={onOpenSearch}
          className="flex h-8 w-full items-center gap-2 rounded-[var(--radius-control)] border border-hairline bg-sunken px-2 text-[13px] text-ink-3 transition-colors hover:border-hairline-strong hover:text-ink-2"
        >
          <Search size={14} className="shrink-0" />
          {!collapsed && (
            <>
              <span>Search</span>
              <span className="ml-auto">
                <Kbd>⌘K</Kbd>
              </span>
            </>
          )}
        </button>
      </div>

      <nav className="flex-1 overflow-y-auto px-2.5 pb-4">
        {NAV.map((group) => (
          <div key={group.group} className="mb-5">
            {!collapsed && (
              <div className="mb-1 px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3">
                {group.group}
              </div>
            )}
            <div className="flex flex-col gap-0.5">
              {group.items.map(({ to, label, icon: Icon, end }) => (
                <NavLink key={to} to={to} end={end} className={({ isActive }) => item(isActive)}>
                  <Icon size={15} className="shrink-0" />
                  {!collapsed && <span>{label}</span>}
                  {collapsed && (
                    <span className="pointer-events-none absolute left-full z-20 ml-2 hidden whitespace-nowrap rounded-md bg-ink px-2 py-1 text-[12px] text-white group-hover:block">
                      {label}
                    </span>
                  )}
                </NavLink>
              ))}
            </div>
          </div>
        ))}

        {!collapsed && favourites.length > 0 && (
          <div className="mb-5">
            <div className="mb-1 flex items-center gap-1.5 px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3">
              <Star size={11} /> Pinned
            </div>
            <div className="flex flex-col gap-0.5">
              {favourites.map((incident) => (
                <button
                  key={incident.id}
                  onClick={() => navigate(`/incidents/${incident.id}`)}
                  className="flex items-center gap-2 rounded-[var(--radius-control)] px-2 py-1.5 text-left text-[13px] text-ink-2 hover:bg-sunken hover:text-ink"
                >
                  <Severity level={incident.severity} dense />
                  <span className="truncate">{incident.title}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {!collapsed && recents.length > 0 && (
          <div>
            <div className="mb-1 px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3">
              Recent
            </div>
            <div className="flex flex-col gap-0.5">
              {recents.slice(0, 4).map((incident) => (
                <button
                  key={incident.id}
                  onClick={() => navigate(`/incidents/${incident.id}`)}
                  className="truncate rounded-[var(--radius-control)] px-2 py-1.5 text-left text-[13px] text-ink-2 hover:bg-sunken hover:text-ink"
                  title={incident.title}
                >
                  {incident.title}
                </button>
              ))}
            </div>
          </div>
        )}
      </nav>
    </aside>
  );
}
