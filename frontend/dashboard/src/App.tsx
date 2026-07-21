import { useEffect, useState } from "react";
import { Link, Route, Routes } from "react-router-dom";
import { ArrowUpRight, LogOut, Waves } from "lucide-react";
import { tokenStore } from "./api";
import { useIncidentStream } from "./ws";
import { Button, Card, EmptyState, IconButton, Input } from "./components/ui";
import { Severity } from "./components/ui/display";
import Sidebar from "./components/Sidebar";
import CommandPalette from "./components/CommandPalette";
import Dashboard from "./pages/Dashboard";
import Incidents from "./pages/Incidents";
import Services from "./pages/Services";
import Dependencies from "./pages/Dependencies";
import Deployments from "./pages/Deployments";
import Logs from "./pages/Logs";
import Metrics from "./pages/Metrics";
import Traces from "./pages/Traces";
import Settings from "./pages/Settings";
import IncidentDetail from "./pages/IncidentDetail";

function SignIn({ onSet }: { onSet: () => void }) {
  const [value, setValue] = useState("");
  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="rise w-full max-w-[380px]">
        <div className="mb-7 flex items-center gap-2.5">
          <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-ink text-white">
            <Waves size={18} />
          </div>
          <div>
            <div className="text-[17px] font-semibold tracking-[-0.01em] text-ink">Traya</div>
            <div className="text-[13px] text-ink-3">Incident intelligence</div>
          </div>
        </div>
        <Card className="p-6">
          <h1 className="text-[15px] font-medium text-ink">Sign in</h1>
          <p className="mt-1 text-[13px] leading-relaxed text-ink-2">
            Paste an access token. Run <code className="text-ink">make token</code> in the repo to
            mint one.
          </p>
          <form
            className="mt-5 flex flex-col gap-3"
            onSubmit={(e) => {
              e.preventDefault();
              if (value.trim()) {
                tokenStore.set(value.trim());
                onSet();
              }
            }}
          >
            <Input
              value={value}
              onChange={setValue}
              placeholder="eyJhbGciOi…"
              ariaLabel="Access token"
              className="w-full font-mono text-[13px]"
            />
            <Button variant="primary" type="submit" className="w-full">
              Continue
            </Button>
          </form>
        </Card>
      </div>
    </div>
  );
}

/** Live incidents surface as a single quiet line — informative, not alarming. */
function LiveBar() {
  const { latest } = useIncidentStream();
  if (!latest || latest.kind === "RESOLVED") return null;
  return (
    <Link
      to={`/incidents/${latest.incident_id}`}
      className="fade flex items-center gap-2.5 border-b border-hairline bg-surface px-7 py-2 text-[13px] hover:bg-sunken/60"
    >
      <span className="relative flex h-2 w-2 shrink-0">
        <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-crit opacity-60" />
        <span className="relative inline-flex h-2 w-2 rounded-full bg-crit" />
      </span>
      <span className="font-medium capitalize text-ink">{latest.kind.toLowerCase()}</span>
      <span className="truncate text-ink-2">{latest.detail.title ?? latest.incident_id}</span>
      {latest.detail.hypothesis && (
        <span className="hidden truncate text-ink-3 md:inline">— {latest.detail.hypothesis}</span>
      )}
      {latest.detail.severity && <Severity level={latest.detail.severity} dense />}
      <ArrowUpRight size={13} className="ml-auto shrink-0 text-ink-3" />
    </Link>
  );
}

export default function App() {
  const [hasToken, setHasToken] = useState(() => Boolean(tokenStore.get()));
  const [collapsed, setCollapsed] = useState(
    () => localStorage.getItem("traya_sidebar") === "collapsed",
  );
  const [paletteOpen, setPaletteOpen] = useState(false);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setPaletteOpen((open) => !open);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  if (!hasToken) return <SignIn onSet={() => setHasToken(true)} />;

  const toggleSidebar = () => {
    setCollapsed((c) => {
      localStorage.setItem("traya_sidebar", c ? "expanded" : "collapsed");
      return !c;
    });
  };

  return (
    <div className="flex h-screen overflow-hidden">
      <Sidebar
        collapsed={collapsed}
        onToggle={toggleSidebar}
        onOpenSearch={() => setPaletteOpen(true)}
      />
      <div className="flex min-w-0 flex-1 flex-col">
        <LiveBar />
        <div className="flex items-center justify-end gap-1 border-b border-hairline bg-surface px-7 py-2">
          <IconButton
            label="Sign out"
            onClick={() => {
              tokenStore.clear();
              setHasToken(false);
            }}
          >
            <LogOut size={15} />
          </IconButton>
        </div>
        <main className="flex-1 overflow-y-auto">
          <div className="mx-auto max-w-[1180px] px-7 py-8">
            <Routes>
              <Route path="/" element={<Dashboard />} />
              <Route path="/incidents" element={<Incidents />} />
              <Route path="/services" element={<Services />} />
              <Route path="/dependencies" element={<Dependencies />} />
              <Route path="/deployments" element={<Deployments />} />
              <Route path="/logs" element={<Logs />} />
              <Route path="/metrics" element={<Metrics />} />
              <Route path="/traces" element={<Traces />} />
              <Route path="/traces/:traceId" element={<Traces />} />
              <Route path="/settings" element={<Settings />} />
              <Route path="/incidents/:id" element={<IncidentDetail />} />
              <Route path="/incidents/:id/rca" element={<IncidentDetail />} />
              <Route path="/incidents/:id/replay" element={<IncidentDetail />} />
              <Route
                path="*"
                element={
                  <EmptyState
                    title="Page not found"
                    description={
                      <>
                        Nothing lives at this address.{" "}
                        <Link to="/" className="text-ink underline">
                          Back to overview
                        </Link>
                      </>
                    }
                  />
                }
              />
            </Routes>
          </div>
        </main>
      </div>
      <CommandPalette open={paletteOpen} onClose={() => setPaletteOpen(false)} />
    </div>
  );
}
