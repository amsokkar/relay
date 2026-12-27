import { QueryClient } from '@tanstack/react-query';

import type { Perspective } from './perspective';

/**
 * TanStack Query wiring for Relay workspace data (Requirements 4.2, 4.6).
 *
 * Query-key convention: every workspace query's key includes the active
 * Role Perspective — `['workspace', perspective, filters]` via
 * `workspaceQueryKey` — so each tab's cache is isolated per perspective and
 * switching perspective (or another tab acting under the other role) never
 * serves one role's payload into the other tab. Product tasks build all
 * workspace queries on this helper; filters arrive later from URL state
 * (`?q=&status=&due=`).
 */

export interface WorkspaceFilters {
  readonly q?: string;
  readonly status?: readonly string[];
  readonly due?: string;
  readonly rail?: string;
  readonly sort?: string;
}

export type WorkspaceQueryKey = readonly [
  'workspace',
  Perspective,
  WorkspaceFilters,
];

/** Perspective-scoped query key for workspace data under the given filters. */
export function workspaceQueryKey(
  perspective: Perspective,
  filters: WorkspaceFilters = {},
): WorkspaceQueryKey {
  return ['workspace', perspective, filters] as const;
}

/** Shared query client; a demo-appropriate short staleness bound. */
export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 5_000,
      refetchOnWindowFocus: true,
      retry: 1,
    },
  },
});
