import type { Perspective } from './perspective';
import type { PaymentStatus, StatusCounts, Workspace } from './types';

/**
 * Workspace view state (tab, search, method, due, sort) and its mapping to
 * the URL (?tab=&q=&rail=&due=&sort=) and to GET /api/workspace parameters.
 * Defaults are omitted from the URL so a plain `/` is each role's default view.
 */
export type TabId =
  | 'needs'
  | 'all'
  | 'changes'
  | 'pending'
  | 'processing'
  | 'completed'
  | 'exceptions'
  | 'withdrawn';

export type RailFilter = '' | 'ACH' | 'WIRE';
export type DueFilter = '' | 'overdue' | 'due_today' | 'due_soon';
export type SortOrder = 'PRIORITY' | 'NEWEST' | 'DUE_FIRST' | 'AMOUNT_DESC' | 'AMOUNT_ASC';

export interface ViewState {
  tab: TabId;
  q: string;
  rail: RailFilter;
  due: DueFilter;
  sort: SortOrder;
}

export const TAB_LABELS: Record<TabId, string> = {
  needs: 'Needs approval',
  all: 'All payments',
  changes: 'Changes requested',
  pending: 'Pending approval',
  processing: 'Processing',
  completed: 'Completed',
  exceptions: 'Exceptions',
  withdrawn: 'Withdrawn',
};

const APPROVER_TABS: TabId[] = [
  'needs',
  'all',
  'changes',
  'processing',
  'completed',
  'exceptions',
  'withdrawn',
];
const PREPARER_TABS: TabId[] = [
  'all',
  'changes',
  'pending',
  'processing',
  'completed',
  'exceptions',
  'withdrawn',
];

export function tabsFor(perspective: Perspective): TabId[] {
  return perspective === 'APPROVER' ? APPROVER_TABS : PREPARER_TABS;
}

export function defaultTab(perspective: Perspective): TabId {
  return tabsFor(perspective)[0];
}

export const SORT_OPTIONS: { value: SortOrder; label: string }[] = [
  { value: 'PRIORITY', label: 'Priority' },
  { value: 'NEWEST', label: 'Newest' },
  { value: 'DUE_FIRST', label: 'Due first' },
  { value: 'AMOUNT_DESC', label: 'Highest amount' },
  { value: 'AMOUNT_ASC', label: 'Lowest amount' },
];

export const DUE_OPTIONS: { value: DueFilter; label: string }[] = [
  { value: '', label: 'Any date' },
  { value: 'overdue', label: 'Overdue' },
  { value: 'due_today', label: 'Due today' },
  { value: 'due_soon', label: 'Due soon' },
];

export const RAIL_OPTIONS: { value: RailFilter; label: string }[] = [
  { value: '', label: 'All methods' },
  { value: 'ACH', label: 'ACH' },
  { value: 'WIRE', label: 'Wire' },
];

export function defaultViewState(perspective: Perspective): ViewState {
  return { tab: defaultTab(perspective), q: '', rail: '', due: '', sort: 'PRIORITY' };
}

/** Parse the URL query, falling back to defaults for unknown or foreign values. */
export function parseViewState(search: string, perspective: Perspective): ViewState {
  const params = new URLSearchParams(search);
  const base = defaultViewState(perspective);
  const tab = params.get('tab') as TabId | null;
  const rail = (params.get('rail') ?? '').toUpperCase();
  const due = (params.get('due') ?? '').toLowerCase();
  const sort = (params.get('sort') ?? '').toUpperCase();
  return {
    tab: tab !== null && tabsFor(perspective).includes(tab) ? tab : base.tab,
    q: params.get('q') ?? '',
    rail: rail === 'ACH' || rail === 'WIRE' ? rail : '',
    due: due === 'overdue' || due === 'due_today' || due === 'due_soon' ? due : '',
    sort: SORT_OPTIONS.some((o) => o.value === sort) ? (sort as SortOrder) : 'PRIORITY',
  };
}

/** Serialize to a query string (no leading "?"), omitting defaults. */
export function serializeViewState(state: ViewState, perspective: Perspective): string {
  const params = new URLSearchParams();
  if (state.tab !== defaultTab(perspective)) params.set('tab', state.tab);
  if (state.q.trim() !== '') params.set('q', state.q);
  if (state.rail !== '') params.set('rail', state.rail);
  if (state.due !== '') params.set('due', state.due);
  if (state.sort !== 'PRIORITY') params.set('sort', state.sort);
  return params.toString();
}

const TAB_STATUSES: Record<TabId, PaymentStatus[]> = {
  needs: ['PENDING_APPROVAL'],
  all: [],
  changes: ['CHANGES_REQUESTED'],
  pending: ['PENDING_APPROVAL'],
  processing: ['PROCESSING'],
  completed: ['COMPLETED'],
  exceptions: ['REJECTED', 'FAILED', 'UNCERTAIN'],
  withdrawn: ['WITHDRAWN'],
};

export function tabStatuses(tab: TabId): PaymentStatus[] {
  return TAB_STATUSES[tab];
}

/** Filters used both as the TanStack query key part and as API parameters. */
export interface ApiFilters {
  q?: string;
  status?: string[];
  due?: string;
  rail?: string;
  sort?: string;
}

export function toApiFilters(state: ViewState): ApiFilters {
  const filters: ApiFilters = {};
  const q = state.q.trim();
  if (q !== '') filters.q = q;
  const status = tabStatuses(state.tab);
  if (status.length > 0) filters.status = [...status];
  if (state.due !== '') filters.due = state.due;
  if (state.rail !== '') filters.rail = state.rail;
  if (state.sort !== 'PRIORITY') filters.sort = state.sort;
  return filters;
}

export function apiQueryString(filters: ApiFilters): string {
  const params = new URLSearchParams();
  if (filters.q) params.set('q', filters.q);
  for (const status of filters.status ?? []) params.append('status', status);
  if (filters.due) params.set('due', filters.due);
  if (filters.rail) params.set('rail', filters.rail);
  if (filters.sort) params.set('sort', filters.sort);
  return params.toString();
}

/** Tab chip count from the workspace-wide status counts. */
export function tabCount(tab: TabId, counts: StatusCounts, totalCount: number): number {
  if (tab === 'all') return totalCount;
  return tabStatuses(tab).reduce((sum, status) => sum + (counts[status] ?? 0), 0);
}

/** Navigating by tab or summary card resets the other controls, as in the prototype. */
export function viewForTab(tab: TabId, due: DueFilter = ''): ViewState {
  return { tab, q: '', rail: '', due, sort: 'PRIORITY' };
}

/** Whether the Approver's pending queue is empty ("You're all caught up."). */
export function isCaughtUp(state: ViewState, workspace: Workspace): boolean {
  return state.tab === 'needs' && (workspace.statusCounts.PENDING_APPROVAL ?? 0) === 0;
}
