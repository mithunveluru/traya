import { useState } from "react";
import { Link, NavLink, Route, Routes } from "react-router-dom";
import { tokenStore } from "./api";
import { useIncidentStream } from "./ws";
import Overview from "./pages/Overview";
import Dependencies from "./pages/Dependencies";
import IncidentDetails from "./pages/IncidentDetails";
import Rca from "./pages/Rca";
import Replay from "./pages/Replay";

function TokenGate({ onSet }: { onSet: () => void }) {
  const [value, setValue] = useState("");
  return (
    <div className="flex h-screen items-center justify-center">
      <div className="w-[28rem] rounded border border-neutral-800 bg-neutral-900 p-6">
        <h1 className="mb-1 text-lg font-semibold">Traya</h1>
        <p className="mb-4 text-sm text-neutral-400">
          Paste an access token (<code className="text-neutral-300">make token</code> in the repo).
        </p>
        <input
          className="mb-3 w-full rounded border border-neutral-700 bg-neutral-950 px-3 py-2 text-sm"
          placeholder="eyJhbGciOi..."
          value={value}
          onChange={(e) => setValue(e.target.value)}
        />
        <button
          className="w-full rounded bg-amber-600 py-2 text-sm font-semibold text-neutral-950 hover:bg-amber-500"
          onClick={() => {
            tokenStore.set(value.trim());
            onSet();
          }}
        >
          Enter
        </button>
      </div>
    </div>
  );
}

/** Live incident toast: conclusion-first — one line and a link, not a wall of data. */
function LiveBanner() {
  const { latest } = useIncidentStream();
  if (!latest || latest.kind === "RESOLVED") {
    return null;
  }
  return (
    <Link
      to={`/incidents/${latest.incident_id}`}
      className="block border-b border-amber-900 bg-amber-950/60 px-4 py-1.5 text-sm text-amber-300 hover:bg-amber-950"
    >
      ⚡ {latest.kind.toLowerCase()} · {latest.detail.title ?? latest.incident_id}
      {latest.detail.hypothesis ? ` — ${latest.detail.hypothesis}` : ""}
    </Link>
  );
}

export default function App() {
  const [hasToken, setHasToken] = useState(() => Boolean(tokenStore.get()));
  if (!hasToken) {
    return <TokenGate onSet={() => setHasToken(true)} />;
  }
  const nav = "px-3 py-1.5 rounded text-sm hover:bg-neutral-800";
  const active = ({ isActive }: { isActive: boolean }) =>
    `${nav} ${isActive ? "bg-neutral-800 text-neutral-100" : "text-neutral-400"}`;
  return (
    <div className="min-h-screen">
      <header className="flex items-center gap-4 border-b border-neutral-800 px-4 py-2.5">
        <Link to="/" className="font-semibold tracking-wide text-amber-500">
          TRAYA
        </Link>
        <nav className="flex gap-1">
          <NavLink to="/" end className={active}>
            Overview
          </NavLink>
          <NavLink to="/dependencies" className={active}>
            Dependencies
          </NavLink>
        </nav>
        <button
          className="ml-auto text-xs text-neutral-500 hover:text-neutral-300"
          onClick={() => {
            tokenStore.clear();
            setHasToken(false);
          }}
        >
          sign out
        </button>
      </header>
      <LiveBanner />
      <main className="mx-auto max-w-6xl px-4 py-6">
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
