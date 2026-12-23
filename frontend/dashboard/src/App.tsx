import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { Link, Route, Routes, useLocation } from "react-router-dom";
import { Waves } from "lucide-react";
import { tokenStore } from "./api";
import { AnimatePresence, motion, MotionConfig } from "framer-motion";
import { Button, Card, CardSkeleton, EmptyState, Input, TooltipProvider } from "./components/ui";
import { riseIn } from "./lib/motion";
import Sidebar from "./components/Sidebar";
import CommandPalette from "./components/CommandPalette";

// Triage is the landing view and must not wait on a chunk; everything else is
// split, which keeps React Flow, D3 and visx out of the first paint entirely.
import Dashboard from "./pages/Dashboard";

const Incidents = lazy(() => import("./pages/Incidents"));
const Services = lazy(() => import("./pages/Services"));
const Dependencies = lazy(() => import("./pages/Dependencies"));
const Deployments = lazy(() => import("./pages/Deployments"));
const Logs = lazy(() => import("./pages/Logs"));
const Metrics = lazy(() => import("./pages/Metrics"));
const Traces = lazy(() => import("./pages/Traces"));
const Settings = lazy(() => import("./pages/Settings"));
const IncidentDetail = lazy(() => import("./pages/IncidentDetail"));

function SignIn({ onSet }: { onSet: () => void }) {
  const [value, setValue] = useState("");
  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="rise w-full max-w-[380px]">
        <div className="mb-7 flex items-center gap-2.5">
          <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-ink text-surface">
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

/**
 * A client-side route change replaces the page without telling anybody: focus
 * stays where it was and no screen reader announces anything. Moving focus to
 * the new view restores the behaviour a full page load would have given.
 */
function useRouteFocus(routeKey: string) {
  const ref = useRef<HTMLDivElement>(null);
  const first = useRef(true);
  useEffect(() => {
    // the initial render is a page load, which already places focus correctly
    if (first.current) {
      first.current = false;
      return;
    }
    ref.current?.focus();
  }, [routeKey]);
  return ref;
}

/**
 * Route transitions are keyed to the *destination*, not the full path: the
 * incident tabs (/incidents/:id/rca, /replay, …) are views of one page, and
 * re-animating the header every time you switch tab would contradict the
 * thing the animation is there to say.
 */
function RoutedViews() {
  const location = useLocation();
  const key = location.pathname.split("/").slice(0, 3).join("/");
  const focusRef = useRouteFocus(key);

  return (
    <AnimatePresence mode="wait" initial={false}>
      <motion.div
        key={key}
        ref={focusRef}
        // -1: reachable by script for the focus move, never a tab stop
        tabIndex={-1}
        className="outline-none"
        variants={riseIn}
        initial="hidden"
        animate="visible"
        exit="exit"
      >
        <Suspense fallback={<CardSkeleton height={420} />}>
          <Routes location={location}>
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
            <Route path="/incidents/:id/postmortem" element={<IncidentDetail />} />
            <Route
              path="*"
              element={
                <EmptyState
                  title="Page not found"
                  description={
                    <>
                      Nothing lives at this address.{" "}
                      <Link to="/" className="text-brand underline">
                        Back to overview
                      </Link>
                    </>
                  }
                />
              }
            />
          </Routes>
        </Suspense>
      </motion.div>
    </AnimatePresence>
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
    // reducedMotion="user" defers to the OS setting for every Framer animation,
    // matching the global CSS guard so the two can't disagree
    <MotionConfig reducedMotion="user">
      <TooltipProvider delayDuration={400} skipDelayDuration={200}>
        <div className="flex h-screen overflow-hidden">
          {/* first tab stop: skip the whole nav rail straight to the content */}
          <a
            href="#main"
            className="sr-only focus:not-sr-only focus:absolute focus:left-3 focus:top-3 focus:z-50 focus:rounded-[var(--radius-control)] focus:bg-surface focus:px-3 focus:py-2 focus:text-[13px] focus:text-ink focus:shadow-[var(--shadow-pop)]"
          >
            Skip to content
          </a>
          <Sidebar
            collapsed={collapsed}
            onToggle={toggleSidebar}
            onOpenSearch={() => setPaletteOpen(true)}
            onSignOut={() => {
              tokenStore.clear();
              setHasToken(false);
            }}
          />
          <div className="flex min-w-0 flex-1 flex-col">
            <main id="main" className="flex-1 overflow-y-auto">
              <div className="mx-auto max-w-[1180px] px-4 py-8 sm:px-7">
                <RoutedViews />
              </div>
            </main>
          </div>
          <CommandPalette open={paletteOpen} onClose={() => setPaletteOpen(false)} />
        </div>
      </TooltipProvider>
    </MotionConfig>
  );
}
