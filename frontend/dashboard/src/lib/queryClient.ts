import { QueryClient } from "@tanstack/react-query";

/**
 * Server state for an operations console. Data is short-lived by nature, so
 * the cache is a de-duplicator and a bridge between views rather than a
 * long-lived store: several surfaces ask for the same incidents at once, and
 * only one request should leave the browser.
 *
 * Refetch on focus is deliberate — coming back to a tab during an incident
 * must not show a stale picture.
 */
export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 15_000,
      gcTime: 5 * 60_000,
      refetchOnWindowFocus: true,
      retry: 1,
    },
  },
});

/** One place for key shapes, so invalidation can't miss a caller. */
export const qk = {
  incidents: ["incidents"] as const,
  services: ["services"] as const,
};
