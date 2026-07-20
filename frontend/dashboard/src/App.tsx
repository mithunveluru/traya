import { useState } from "react";
import { Link, NavLink, Route, Routes } from "react-router-dom";
import { tokenStore } from "./api";
import { useIncidentStream } from "./ws";
import { Button, Input, Panel } from "./components/ui";
import Overview from "./pages/Overview";
import Dependencies from "./pages/Dependencies";
import IncidentDetails from "./pages/IncidentDetails";
import Rca from "./pages/Rca";
import Replay from "./pages/Replay";

function TokenGate({ onSet }: { onSet: () => void }) {
  const [value, setValue] = useState("");
  return (
    <div className="flex h-screen items-center justify-center px-4">
      <Panel className="w-full max-w-sm p-6">
        <h1 className="text-base font-semibold text-slate-900">Traya</h1>
        <p className="mt-1 mb-4 text-sm text-slate-500">
          Paste an access token — run <code className="text-slate-700">make token</code> in the repo.
        </p>
        <form
          className="flex flex-col gap-3"
          onSubmit={(e) => {
            e.preventDefault();
            if (value.trim()) {
              tokenStore.set(value.trim());
              onSet();
            }
          }}
        >
          <Input value={value} onChange={setValue} placeholder="eyJhbGciOi…" ariaLabel="Access token" />
          <Button variant="primary" type="submit">
            Continue
          </Button>
        </form>
      </Panel>
    </div>
  );
}

/**
 * Live incidents arrive as a single quiet line, not a coloured banner: it
 * states what changed and links to it. Resolutions are not interruptions.
 */
function LiveNotice() {
  const { latest } = useIncidentStream();
  if (!latest || latest.kind === "RESOLVED") {
    return null;
  }
  const title = latest.detail.title ?? latest.incident_id;
  return (
    <div className="border-b border-slate-200 bg-white">
      <div className="mx-auto flex max-w-6xl items-center gap-2 px-6 py-2 text-sm">
        <span className="inline-block h-1.5 w-1.5 rounded-full bg-red-500" aria-hidden />
        <span className="text-slate-500">{latest.kind.toLowerCase()}</span>
        <Link to={`/incidents/${latest.incident_id}`} className="text-slate-900 hover:underline">
          {title}
        </Link>
        {latest.detail.hypothesis && (
          <span className="truncate text-slate-500">— {latest.detail.hypothesis}</span>
        )}
      </div>
    </div>
  );
}

export default function App() {
  const [hasToken, setHasToken] = useState(() => Boolean(tokenStore.get()));
  if (!hasToken) {
    return <TokenGate onSet={() => setHasToken(true)} />;
  }
  const link = ({ isActive }: { isActive: boolean }) =>
    `border-b-2 pb-2.5 pt-3 text-sm transition-colors ${
      isActive
        ? "border-indigo-600 font-medium text-slate-900"
        : "border-transparent text-slate-600 hover:text-slate-900"
    }`;
  return (
    <div className="min-h-screen">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-6xl items-center gap-6 px-6">
          <Link to="/" className="py-3 text-sm font-semibold text-slate-900">
            Traya
          </Link>
          <nav className="flex gap-5">
            <NavLink to="/" end className={link}>
              Overview
            </NavLink>
            <NavLink to="/dependencies" className={link}>
              Dependencies
            </NavLink>
          </nav>
          <button
            className="ml-auto text-sm text-slate-500 hover:text-slate-900"
            onClick={() => {
              tokenStore.clear();
              setHasToken(false);
            }}
          >
            Sign out
          </button>
        </div>
      </header>
      <LiveNotice />
      <main className="mx-auto max-w-6xl px-6 py-8">
        <Routes>
          <Route path="/" element={<Overview />} />
          <Route path="/dependencies" element={<Dependencies />} />
          <Route path="/incidents/:id" element={<IncidentDetails />} />
          <Route path="/incidents/:id/rca" element={<Rca />} />
          <Route path="/incidents/:id/replay" element={<Replay />} />
        </Routes>
      </main>
    </div>
  );
}
