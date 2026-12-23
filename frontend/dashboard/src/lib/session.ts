import { tokenStore } from "../api";

export interface Claims {
  tenant?: string;
  role?: string;
  exp?: number;
}

/**
 * Reads the token's claims for display and for hiding controls the server
 * would refuse anyway. This is not authorisation — the server derives tenant
 * and role from the token itself and is the only thing enforcing them.
 */
export function readClaims(token: string | null = tokenStore.get()): Claims {
  if (!token) return {};
  try {
    const [, payload] = token.split(".");
    return JSON.parse(atob(payload.replace(/-/g, "+").replace(/_/g, "/")));
  } catch {
    return {};
  }
}

export function isResponder(claims: Claims = readClaims()): boolean {
  return claims.role === "responder" || claims.role === "admin";
}

export function isAdmin(claims: Claims = readClaims()): boolean {
  return claims.role === "admin";
}
