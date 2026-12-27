import { useCallback, useSyncExternalStore } from 'react';

/**
 * Client-side Role Perspective store (Requirements 4.5, 4.6).
 *
 * The perspective is purely per-tab client state: it travels with every API
 * request as the `X-Relay-Perspective` header (see lib/api.ts) and is never
 * sent to, stored on, or resolved by a perspective endpoint. sessionStorage
 * (not localStorage) keeps the selection scoped to this tab, so two tabs of
 * one shared Demo Session can hold different perspectives concurrently.
 */

export type Perspective = 'PREPARER' | 'APPROVER';

export const PERSPECTIVES: readonly Perspective[] = ['PREPARER', 'APPROVER'];

const STORAGE_KEY = 'relay.perspective';

/** A new tab opens as the Approver (David) unless it already stored a choice (Requirement 4.7). */
export const DEFAULT_PERSPECTIVE: Perspective = 'APPROVER';

function isPerspective(value: unknown): value is Perspective {
  return value === 'PREPARER' || value === 'APPROVER';
}

function readStoredPerspective(): Perspective {
  try {
    const stored = window.sessionStorage.getItem(STORAGE_KEY);
    return isPerspective(stored) ? stored : DEFAULT_PERSPECTIVE;
  } catch {
    // Storage unavailable (blocked or unsupported); fall back to the default.
    return DEFAULT_PERSPECTIVE;
  }
}

let current: Perspective = readStoredPerspective();
const listeners = new Set<() => void>();

function emit(): void {
  for (const listener of listeners) {
    listener();
  }
}

/** Current perspective of this tab, for non-React callers such as apiFetch. */
export function getPerspective(): Perspective {
  return current;
}

/** Switch this tab's perspective and persist it for the tab's lifetime. */
export function setPerspective(next: Perspective): void {
  current = next;
  try {
    window.sessionStorage.setItem(STORAGE_KEY, next);
  } catch {
    // Persistence unavailable; the in-memory selection still applies.
  }
  emit();
}

/** Subscribe to perspective changes; returns an unsubscribe function. */
export function subscribePerspective(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** React accessor for the active perspective and a setter. */
export function usePerspective(): [Perspective, (next: Perspective) => void] {
  const perspective = useSyncExternalStore(subscribePerspective, getPerspective);
  const set = useCallback((next: Perspective) => {
    setPerspective(next);
  }, []);
  return [perspective, set];
}
