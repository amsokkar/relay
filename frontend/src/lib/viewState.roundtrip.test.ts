import { describe, expect, it } from 'vitest';
import {
  DUE_OPTIONS,
  RAIL_OPTIONS,
  SORT_OPTIONS,
  apiQueryString,
  parseViewState,
  serializeViewState,
  tabsFor,
  toApiFilters,
  type ViewState,
} from './viewState';
import type { Perspective } from './perspective';

/**
 * Filter URL round trip (Requirements 4.6, 11.14-11.17): every combination of
 * tab, search, method, due filter, and sort survives serialize -> parse for
 * both roles, and maps to the API parameters the workspace endpoint expects.
 */

const PERSPECTIVES: Perspective[] = ['PREPARER', 'APPROVER'];
const SEARCHES = ['', 'pacific', 'PE-2024-0142', 'a&b=c', 'caf\u00e9 \u2013 100%', 'x y+z#?/'];

function allStates(perspective: Perspective): ViewState[] {
  const states: ViewState[] = [];
  for (const tab of tabsFor(perspective)) {
    for (const q of SEARCHES) {
      for (const rail of RAIL_OPTIONS) {
        for (const due of DUE_OPTIONS) {
          for (const sort of SORT_OPTIONS) {
            states.push({ tab, q, rail: rail.value, due: due.value, sort: sort.value });
          }
        }
      }
    }
  }
  return states;
}

describe('filter URL round trip', () => {
  it.each(PERSPECTIVES)('restores every control combination exactly for %s', (perspective) => {
    const states = allStates(perspective);
    expect(states.length).toBeGreaterThan(1000);
    for (const state of states) {
      const url = serializeViewState(state, perspective);
      expect(parseViewState(url, perspective)).toEqual(state);
      // Idempotent: re-serializing the parsed state yields the same URL.
      expect(serializeViewState(parseViewState(url, perspective), perspective)).toBe(url);
    }
  });

  it('omits every default so the plain URL is the default view', () => {
    for (const perspective of PERSPECTIVES) {
      const url = serializeViewState(parseViewState('', perspective), perspective);
      expect(url).toBe('');
    }
  });

  it('survives being embedded in a full URL and read back through URLSearchParams', () => {
    const state: ViewState = { tab: 'changes', q: 'a&b=c d', rail: 'WIRE', due: 'overdue', sort: 'DUE_FIRST' };
    const href = `https://relay.test/?${serializeViewState(state, 'PREPARER')}`;
    expect(parseViewState(new URL(href).search, 'PREPARER')).toEqual(state);
  });

  it('normalizes a whitespace-only search to no search', () => {
    const url = serializeViewState({ ...parseViewState('', 'PREPARER'), q: '   ' }, 'PREPARER');
    expect(url).toBe('');
  });
});

describe('API parameter mapping across every combination', () => {
  it.each(PERSPECTIVES)('encodes exactly the active controls for %s', (perspective) => {
    for (const state of allStates(perspective)) {
      const params = new URLSearchParams(apiQueryString(toApiFilters(state)));
      const keys = [...new Set([...params.keys()])].sort();
      const expected = [
        ...(state.q.trim() !== '' ? ['q'] : []),
        ...(state.tab === 'all' ? [] : ['status']),
        ...(state.due !== '' ? ['due'] : []),
        ...(state.rail !== '' ? ['rail'] : []),
        ...(state.sort !== 'PRIORITY' ? ['sort'] : []),
      ].sort();
      expect(keys).toEqual(expected);
      expect(params.get('q') ?? '').toBe(state.q.trim());
      expect(params.get('rail') ?? '').toBe(state.rail);
      expect(params.get('due') ?? '').toBe(state.due);
      expect(params.get('sort') ?? 'PRIORITY').toBe(state.sort);
    }
  });

  it('sends the search text verbatim after URL decoding', () => {
    const q = 'a&b=c d+e%f';
    const params = new URLSearchParams(apiQueryString(toApiFilters({ ...parseViewState('', 'PREPARER'), q })));
    expect(params.get('q')).toBe(q);
  });

  it('repeats the status parameter for multi-status tabs and orders statuses stably', () => {
    const filters = toApiFilters({ ...parseViewState('', 'APPROVER'), tab: 'exceptions' });
    expect(apiQueryString(filters)).toBe('status=REJECTED&status=FAILED&status=UNCERTAIN');
  });
});
