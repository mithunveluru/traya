import { useCallback, useEffect, useState } from "react";

// Small, local-only preferences: which incidents you pinned and which you
// looked at last. Navigation memory, nothing more — never sent anywhere.

const FAVOURITES = "traya_favourites";
const RECENTS = "traya_recents";

export interface RecentIncident {
  id: string;
  title: string;
  severity: string;
}

function read<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

function write(key: string, value: unknown) {
  localStorage.setItem(key, JSON.stringify(value));
  // same-tab listeners: `storage` only fires cross-tab
  window.dispatchEvent(new CustomEvent("traya:prefs"));
}

function usePrefsValue<T>(key: string, fallback: T): T {
  const [value, setValue] = useState<T>(() => read(key, fallback));
  useEffect(() => {
    const sync = () => setValue(read(key, fallback));
    window.addEventListener("traya:prefs", sync);
    window.addEventListener("storage", sync);
    return () => {
      window.removeEventListener("traya:prefs", sync);
      window.removeEventListener("storage", sync);
    };
    // fallback is a literal at every call site
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
  return value;
}

export function useFavourites() {
  const ids = usePrefsValue<string[]>(FAVOURITES, []);
  const toggle = useCallback((id: string) => {
    const current = read<string[]>(FAVOURITES, []);
    write(FAVOURITES, current.includes(id) ? current.filter((x) => x !== id) : [id, ...current]);
  }, []);
  return { ids, toggle, isFavourite: (id: string) => ids.includes(id) };
}

export function useRecents() {
  return usePrefsValue<RecentIncident[]>(RECENTS, []);
}

/** Drops pinned and recent incidents; the token is cleared separately on sign out. */
export function clearPrefs() {
  localStorage.removeItem(FAVOURITES);
  localStorage.removeItem(RECENTS);
  window.dispatchEvent(new CustomEvent("traya:prefs"));
}

/**
 * Drops pinned and recent entries whose incident no longer exists. Only ever
 * called with a successfully fetched list — a failed request must not be read
 * as "every incident was deleted".
 */
export function prune(liveIds: string[]) {
  const live = new Set(liveIds);
  const recents = read<RecentIncident[]>(RECENTS, []);
  const favourites = read<string[]>(FAVOURITES, []);
  const keptRecents = recents.filter((r) => live.has(r.id));
  const keptFavourites = favourites.filter((id) => live.has(id));
  if (keptRecents.length !== recents.length) write(RECENTS, keptRecents);
  if (keptFavourites.length !== favourites.length) write(FAVOURITES, keptFavourites);
}

/** Records a visit; keeps the six most recent, most-recent first. */
export function noteVisit(incident: RecentIncident) {
  const current = read<RecentIncident[]>(RECENTS, []).filter((r) => r.id !== incident.id);
  write(RECENTS, [incident, ...current].slice(0, 6));
}
