import { describe, expect, it } from 'vitest';
import {
  apiQueryString,
  defaultViewState,
  parseViewState,
  serializeViewState,
  tabCount,
  tabsFor,
  toApiFilters,
  viewForTab,
  type ViewState,
} from './viewState';
import type { StatusCounts } from './types';

const counts: StatusCounts = {
  PENDING_APPROVAL: 3,
  CHANGES_REQUESTED: 2,
  PROCESSING: 0,
  UNCERTAIN: 1,
  COMPLETED: 15,
  REJECTED: 3,
  FAILED: 2,
  WITHDRAWN: 2,
};

describe('URL <-> view state', () => {
  it('uses each role default tab and omits defaults from the URL', () => {
    expect(defaultViewState('APPROVER').tab).toBe('needs');
    expect(defaultViewState('PREPARER').tab).toBe('all');
    expect(serializeViewState(defaultViewState('APPROVER'), 'APPROVER')).toBe('');
    expect(serializeViewState(defaultViewState('PREPARER'), 'PREPARER')).toBe('');
  });

  it('round-trips every control', () => {
    const state: ViewState = { tab: 'exceptions', q: 'pacific 0142', rail: 'WIRE', due: 'due_soon', sort: 'AMOUNT_DESC' };
    const url = serializeViewState(state, 'APPROVER');
    expect(parseViewState(url, 'APPROVER')).toEqual(state);
  });

  it('ignores tabs and values that do not belong to the role', () => {
    expect(parseViewState('tab=needs', 'PREPARER').tab).toBe('all');
    expect(parseViewState('tab=pending', 'APPROVER').tab).toBe('needs');
    const parsed = parseViewState('rail=cheque&due=never&sort=RANDOM', 'APPROVER');
    expect([parsed.rail, parsed.due, parsed.sort]).toEqual(['', '', 'PRIORITY']);
  });
});

describe('API parameter mapping', () => {
  it('maps the default view to no parameters', () => {
    expect(apiQueryString(toApiFilters(defaultViewState('PREPARER')))).toBe('');
  });

  it('maps tabs to status parameters, including the Exceptions group', () => {
    expect(apiQueryString(toApiFilters(viewForTab('needs')))).toBe('status=PENDING_APPROVAL');
    expect(apiQueryString(toApiFilters(viewForTab('pending')))).toBe('status=PENDING_APPROVAL');
    expect(apiQueryString(toApiFilters(viewForTab('exceptions')))).toBe(
      'status=REJECTED&status=FAILED&status=UNCERTAIN',
    );
  });

  it('maps search, method, due, and sort', () => {
    const state: ViewState = { tab: 'all', q: '  RLY-65 ', rail: 'ACH', due: 'overdue', sort: 'DUE_FIRST' };
    expect(apiQueryString(toApiFilters(state))).toBe('q=RLY-65&due=overdue&rail=ACH&sort=DUE_FIRST');
  });

  it('opens the Overdue summary card as All payments with due=overdue', () => {
    const state = viewForTab('all', 'overdue');
    expect(apiQueryString(toApiFilters(state))).toBe('due=overdue');
  });
});


describe('tabs and counts', () => {
  it('orders tabs per role', () => {
    expect(tabsFor('APPROVER')).toEqual(['needs', 'all', 'changes', 'processing', 'completed', 'exceptions', 'withdrawn']);
    expect(tabsFor('PREPARER')).toEqual(['all', 'changes', 'pending', 'processing', 'completed', 'exceptions', 'withdrawn']);
  });

  it('counts tabs from workspace-wide status counts', () => {
    expect(tabCount('needs', counts, 28)).toBe(3);
    expect(tabCount('all', counts, 28)).toBe(28);
    expect(tabCount('exceptions', counts, 28)).toBe(6);
  });
});
