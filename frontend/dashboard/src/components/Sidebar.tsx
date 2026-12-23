import { useEffect, useMemo } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import {
  Activity,
  ChevronsLeft,
  ChevronsRight,
  GitCommitHorizontal,
  LayoutDashboard,
  LineChart,
  LogOut,
  ScrollText,
  Search,
  Server,
  Settings as SettingsIcon,
  Share2,
  Star,
  Waves,
  Waypoints,
} from "lucide-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "../api";
import { qk } from "../lib/queryClient";
import { Badge, Kbd } from "./ui";
import { Severity } from "./ui/display";
import NavItem from "./nav/NavItem";
import NavGroup from "./nav/NavGroup";
import { prune, useFavourites, useRecents } from "../lib/prefs";
import { readClaims } from "../lib/session";
import { useMediaQuery } from "../lib/useMediaQuery";
import { useIncidentStream } from "../ws";

/**
 * Primary navigation. Six destinations instead of nine — telemetry explorers
 * are one idea, not three — with the workspace above and operational state
 * below, so the nav answers "where am I" and "is anything broken" without a
 * page load.
 *
 * Below `lg` the rail is always the icon form: a tablet has no room for 228px
 * of chrome, and an always-visible rail beats an overlay drawer that would
 * need a backdrop, a focus trap and scroll locking to be correct.
 */

const EXPLORE = ["/metrics", "/traces", "/logs"];

export default function Sidebar({
  collapsed,
  onToggle,
  onOpenSearch,
  onSignOut,
}: {
  collapsed: boolean;
  onToggle: () => void;
  onOpenSearch: () => void;
  onSignOut: () => void;
}) {
  const navigate = useNavigate();
  const { pathname } = useLocation();
  const recents = useRecents();
  const { ids: favouriteIds } = useFavourites();
  const favourites = recents.filter((r) => favouriteIds.includes(r.id));
  // base64-decoding and parsing the token on every render is pure waste — the
  // claims cannot change without a sign-out, which remounts this
  const claims = useMemo(() => readClaims(), []);
  const { tick } = useIncidentStream();
  const queryClient = useQueryClient();

  const wide = useMediaQuery("(min-width: 1024px)");
  const rail = collapsed || !wide;

  // shared with the palette and the incident views — one request leaves the
  // browser however many surfaces are asking
  const { data: incidents } = useQuery({
    queryKey: qk.incidents,
    queryFn: () => api.incidents().then((r) => r.data),
  });

  // a live event invalidates rather than refetches, so every subscriber
  // updates from one response
  useEffect(() => {
    if (tick > 0) queryClient.invalidateQueries({ queryKey: qk.incidents });
  }, [tick, queryClient]);

  useEffect(() => {
    if (incidents) prune(incidents.map((i) => i.id));
  }, [incidents]);

  const open = (incidents ?? []).filter((i) => i.status !== "resolved");
  // the API does not promise an order, and "newest" has to actually be newest
  const newest = [...open].sort((a, b) => (b.onset_at ?? "").localeCompare(a.onset_at ?? ""))[0];

  return (
    <aside
      className={`flex shrink-0 flex-col border-r border-hairline bg-sidebar transition-[width] duration-200 ${
        rail ? "w-[60px]" : "w-[228px]"
      }`}
    >
      <div className="flex h-14 items-center gap-2 px-3">
        <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-ink text-surface">
          <Waves size={15} />
        </div>
        {!rail && (
          <div className="min-w-0">
            <div className="text-[14px] font-semibold leading-tight tracking-[-0.01em] text-ink">
              Traya
            </div>
            <div className="truncate text-[11px] leading-tight text-ink-3">
              {claims.tenant ?? "unknown tenant"}
              {claims.role && ` · ${claims.role}`}
            </div>
          </div>
        )}
        <button
          onClick={onToggle}
          aria-label={collapsed ? "Expand sidebar" : "Collapse sidebar"}
          className="ml-auto hidden h-7 w-7 items-center justify-center rounded-md text-ink-3 hover:bg-surface hover:text-ink lg:flex"
        >
          {collapsed ? <ChevronsRight size={15} /> : <ChevronsLeft size={15} />}
        </button>
      </div>

      <div className="px-2.5 pb-2">
        <button
          onClick={onOpenSearch}
          title="Search"
          className="flex h-8 w-full items-center gap-2 rounded-[var(--radius-control)] border border-hairline bg-surface px-2 text-[13px] text-ink-3 transition-colors hover:border-hairline-strong hover:text-ink-2"
        >
          <Search size={14} className="shrink-0" />
          {!rail && (
            <>
              <span>Search</span>
              <span className="ml-auto">
                <Kbd>⌘K</Kbd>
              </span>
            </>
          )}
        </button>
      </div>

      <nav aria-label="Primary" className="relative flex-1 overflow-y-auto px-2.5 pb-4">
        <div className="flex flex-col gap-0.5">
          <NavItem to="/" label="Overview" icon={LayoutDashboard} end rail={rail} />
          <NavItem
            to="/incidents"
            label="Incidents"
            icon={Activity}
            rail={rail}
            badge={
              open.length > 0 && !rail ? (
                <Badge tone="crit" className="tnum">
                  {open.length}
                </Badge>
              ) : null
            }
          />
          <NavItem to="/services" label="Services" icon={Server} rail={rail} />
          <NavItem to="/dependencies" label="Dependencies" icon={Share2} rail={rail} />
        </div>

        <div className="mt-1">
          {rail ? (
            <div className="flex flex-col gap-0.5">
              <NavItem to="/metrics" label="Metrics" icon={LineChart} rail />
              <NavItem to="/traces" label="Traces" icon={Waypoints} rail />
              <NavItem to="/logs" label="Logs" icon={ScrollText} rail />
            </div>
          ) : (
            <NavGroup
              title="Explore"
              storageKey="traya_nav_explore"
              hasActiveChild={EXPLORE.some((p) => pathname.startsWith(p))}
            >
              <NavItem to="/metrics" label="Metrics" icon={LineChart} rail={false} nested />
              <NavItem to="/traces" label="Traces" icon={Waypoints} rail={false} nested />
              <NavItem to="/logs" label="Logs" icon={ScrollText} rail={false} nested />
            </NavGroup>
          )}
        </div>

        <div className="mt-1 flex flex-col gap-0.5">
          <NavItem to="/deployments" label="Deployments" icon={GitCommitHorizontal} rail={rail} />
        </div>

        {!rail && favourites.length > 0 && (
          <div className="mt-5">
            <div className="mb-1 flex items-center gap-1.5 px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3">
              <Star size={11} /> Pinned
            </div>
            <div className="flex flex-col gap-0.5">
              {favourites.map((incident) => (
                <button
                  key={incident.id}
                  onClick={() => navigate(`/incidents/${incident.id}`)}
                  className="flex items-center gap-2 rounded-[var(--radius-control)] px-2 py-1.5 text-left text-[13px] text-ink-2 transition-colors hover:bg-surface/70 hover:text-ink"
                >
                  <Severity level={incident.severity} dense />
                  <span className="truncate">{incident.title}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {!rail && recents.length > 0 && (
          <div className="mt-5">
            <div className="mb-1 px-2 text-[11px] font-medium uppercase tracking-wider text-ink-3">
              Recent
            </div>
            <div className="flex flex-col gap-0.5">
              {recents.slice(0, 4).map((incident) => (
                <button
                  key={incident.id}
                  onClick={() => navigate(`/incidents/${incident.id}`)}
                  className="truncate rounded-[var(--radius-control)] px-2 py-1.5 text-left text-[13px] text-ink-2 transition-colors hover:bg-surface/70 hover:text-ink"
                  title={incident.title}
                >
                  {incident.title}
                </button>
              ))}
            </div>
          </div>
        )}
      </nav>

      {/* Operational state, announced — this replaces the strip that used to
          shove the page down whenever an incident opened. */}
      <Link
        to={newest ? `/incidents/${newest.id}` : "/incidents"}
        aria-live="polite"
        title={newest ? newest.title : "No open incidents"}
        className="border-t border-hairline px-3 py-2.5 transition-colors hover:bg-surface/70"
      >
        <span className="flex items-center gap-2">
          <span className="relative flex h-2 w-2 shrink-0">
            {open.length > 0 && (
              <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-crit opacity-60" />
            )}
            <span
              className={`relative inline-flex h-2 w-2 rounded-full ${open.length > 0 ? "bg-crit" : "bg-ok"}`}
            />
          </span>
          {!rail && (
            <span className="truncate text-[12px] font-medium text-ink">
              {open.length === 0
                ? "No open incidents"
                : `${open.length} open incident${open.length > 1 ? "s" : ""}`}
            </span>
          )}
        </span>
        {!rail && newest && (
          <span className="mt-0.5 block truncate text-[11px] text-ink-3">{newest.title}</span>
        )}
      </Link>

      <div
        className={`flex gap-0.5 border-t border-hairline px-2.5 py-2 ${
          rail ? "flex-col" : "items-center"
        }`}
      >
        <NavItem to="/settings" label="Settings" icon={SettingsIcon} rail={rail} />
        <button
          onClick={onSignOut}
          title="Sign out"
          aria-label="Sign out"
          className={`group flex h-8 items-center justify-center rounded-[var(--radius-control)] text-ink-3 transition-colors hover:bg-surface/70 hover:text-ink ${
            rail ? "w-full" : "ml-auto w-8"
          }`}
        >
          <LogOut size={15} />
        </button>
      </div>
    </aside>
  );
}
