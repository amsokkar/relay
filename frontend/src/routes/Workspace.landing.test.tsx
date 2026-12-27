// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Perspective } from '@/lib/perspective';
import {
  SEED_STATUS_COUNTS,
  installDomShims,
  installFakeApi,
  jsonResponse,
  paymentFixture,
  workspaceFixture,
  type FakeApi,
} from '@/test/dom';

/** Sarah's initial view (I22), exercised on the real Workspace route. */
const realFetch = globalThis.fetch;
let api: FakeApi;

async function load(perspective: Perspective, url = '/') {
  vi.resetModules();
  window.sessionStorage.setItem('relay.perspective', perspective);
  const { default: WorkspaceRoute } = await import('./Workspace');
  const channel = await import('@/lib/workspaceChannel');
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 5_000 } } });
  let search = '';
  function Probe() {
    search = useLocation().search;
    return null;
  }
  const container = document.body.appendChild(document.createElement('div'));
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[url]}>
        <Probe />
        <WorkspaceRoute />
      </MemoryRouter>
    </QueryClientProvider>,
    { container },
  );
  return { ui: within(container), client, broadcast: channel.broadcastWorkspaceInvalidated, location: () => search };
}

const pending = paymentFixture({ paymentId: 65, status: 'PENDING_APPROVAL', currentRevisionId: 63 });
const correction = paymentFixture({
  paymentId: 68,
  reference: 'RLY-68',
  status: 'CHANGES_REQUESTED',
  vendorName: 'Summit Electrical',
  vendorCode: 'SUMMIT_ELECTRICAL',
  invoiceNumber: 'INV-3092',
  currentRevisionId: 70,
  latestReviewReason: 'Please verify the invoice amount against the purchase order.',
});

beforeEach(() => {
  installDomShims();
  window.localStorage.setItem('relay.introSeen', '1');
  api = installFakeApi({
    PREPARER: workspaceFixture('PREPARER', [correction, pending]),
    APPROVER: workspaceFixture('APPROVER', [pending, correction]),
  });
});

afterEach(() => {
  cleanup();
  document.body.innerHTML = '';
  globalThis.fetch = realFetch;
  window.sessionStorage.clear();
  window.localStorage.clear();
  vi.restoreAllMocks();
});

function tab(ui: ReturnType<typeof within>, name: RegExp): HTMLElement {
  return within(ui.getByRole('navigation', { name: 'Payment views' })).getByRole('button', { name });
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 80));

describe("Sarah's initial view (I22)", () => {
  it('lands on Changes requested with the first correction and David’s feedback shown', async () => {
    const sarah = await load('PREPARER');
    await waitFor(() => expect(sarah.location()).toBe('?tab=changes'));
    await waitFor(() => expect(tab(sarah.ui, /^Changes requested/).getAttribute('aria-current')).toBe('page'));
    expect(await sarah.ui.findByText(correction.latestReviewReason as string, {}, { timeout: 3000 })).toBeTruthy();
    expect(sarah.ui.getByRole('heading', { name: 'Summit Electrical' })).toBeTruthy();
  });

  it('stays on All payments when nothing needs correcting', async () => {
    api.serve('PREPARER', {
      ...workspaceFixture('PREPARER', [pending]),
      statusCounts: { ...SEED_STATUS_COUNTS, CHANGES_REQUESTED: 0 },
    });
    const sarah = await load('PREPARER');
    await sarah.ui.findByText('My payments');
    await waitFor(() => expect(tab(sarah.ui, /^All payments/).getAttribute('aria-current')).toBe('page'));
    await settle();
    expect(sarah.location()).toBe('');
  });

  it('keeps an explicit All payments choice through refreshes, cross-tab signals and reloads', async () => {
    const sarah = await load('PREPARER');
    await waitFor(() => expect(sarah.location()).toBe('?tab=changes'));
    fireEvent.click(tab(sarah.ui, /^All payments/));
    await waitFor(() => expect(sarah.location()).toBe(''));
    sarah.broadcast(4);
    await sarah.client.invalidateQueries({ queryKey: ['workspace'] });
    await settle();
    expect(sarah.location()).toBe('');
    await waitFor(() => expect(tab(sarah.ui, /^All payments/).getAttribute('aria-current')).toBe('page'));

    cleanup();
    const reloaded = await load('PREPARER');
    await reloaded.ui.findByText('My payments');
    await settle();
    expect(reloaded.location()).toBe('');
    await waitFor(() => expect(tab(reloaded.ui, /^All payments/).getAttribute('aria-current')).toBe('page'));
  });

  it('lands again when switching from David to Sarah, and leaves David on Needs approval', async () => {
    const david = await load('APPROVER');
    await david.ui.findByText('Payments');
    await waitFor(() => expect(tab(david.ui, /^Needs approval/).getAttribute('aria-current')).toBe('page'));
    fireEvent.click(david.ui.getByRole('button', { name: /^Sarah/ }));
    await waitFor(() => expect(david.location()).toBe('?tab=changes'));
    expect(await david.ui.findByText(correction.latestReviewReason as string, {}, { timeout: 3000 })).toBeTruthy();
  });

  it('does not open the mobile drawer when landing on a narrow screen', async () => {
    const media = window.matchMedia;
    window.matchMedia = ((query: string) => ({ ...media(query), matches: true })) as typeof window.matchMedia;
    const sarah = await load('PREPARER');
    await waitFor(() => expect(sarah.location()).toBe('?tab=changes'));
    await settle();
    expect(document.querySelector('#drawer')).toBeNull();
  });
});

/** A reply released by hand, to settle a request after the user has moved on. */
function held() {
  let release: (response: Response) => void = () => undefined;
  const promise = new Promise<Response>((resolve) => {
    release = resolve;
  });
  return { promise, release };
}

describe('Sarah landing remediation', () => {
  const changesCalls = () =>
    api.to('/api/workspace').filter((c) => new URLSearchParams(c.search).get('status') === 'CHANGES_REQUESTED');

  it("lands on an unfiltered Changes requested view even with David's filters retained", async () => {
    const david = await load('APPROVER', '/?q=Pacific&rail=WIRE&sort=AMOUNT_DESC');
    await david.ui.findByText('Payments');
    fireEvent.click(david.ui.getByRole('button', { name: /^Sarah/ }));
    await waitFor(() => expect(david.location()).toBe('?tab=changes'));
    await waitFor(() => expect(changesCalls().length).toBeGreaterThan(0));
    const params = new URLSearchParams(changesCalls()[0].search);
    expect([params.get('q'), params.get('rail'), params.get('sort')]).toEqual([null, null, null]);
  });

  it("never lets David's pending search reappear after switching to Sarah", async () => {
    const david = await load('APPROVER');
    await david.ui.findByText('Payments');
    const search = david.ui.getByLabelText('Search payments');
    fireEvent.change(search, { target: { value: 'Pacific' } });
    // Switch inside the 250 ms search debounce, then wait well past it.
    fireEvent.click(david.ui.getByRole('button', { name: /^Sarah/ }));
    await waitFor(() => expect(david.location()).toBe('?tab=changes'));
    await new Promise((resolve) => setTimeout(resolve, 400));
    expect(david.location()).toBe('?tab=changes');
    const searched = api.to('/api/workspace').filter((c) => c.perspective === 'PREPARER' && c.search.includes('q='));
    expect(searched).toHaveLength(0);
  });

  it('decides from a fresh workspace response, never from stale cached counts', async () => {
    const sarah = await load('PREPARER');
    await waitFor(() => expect(sarah.location()).toBe('?tab=changes'));
    fireEvent.click(tab(sarah.ui, /^All payments/));
    await waitFor(() => expect(sarah.location()).toBe(''));
    // The cache now holds Sarah's All payments view, with two corrections.
    await waitFor(() => expect(sarah.client.isFetching()).toBe(0));
    fireEvent.click(sarah.ui.getByRole('button', { name: /^David/ }));
    await sarah.ui.findByText('Payments');
    // Meanwhile the corrections were resubmitted: the fresh response has none.
    const none = { ...SEED_STATUS_COUNTS, CHANGES_REQUESTED: 0 };
    api.serve('PREPARER', { ...workspaceFixture('PREPARER', [pending]), statusCounts: none });
    const before = api.to('/api/workspace').length;
    fireEvent.click(sarah.ui.getByRole('button', { name: /^Sarah/ }));
    const fresh = () => api.to('/api/workspace').slice(before).filter((c) => c.perspective === 'PREPARER');
    await waitFor(() => expect(fresh().length).toBeGreaterThan(0));
    await waitFor(() => expect(sarah.client.isFetching()).toBe(0));
    await waitFor(() => expect(tab(sarah.ui, /^All payments/).getAttribute('aria-current')).toBe('page'));
    expect(sarah.location()).toBe('');
  });

  it("never lets a delayed landing response override Sarah's own navigation", async () => {
    const reply = held();
    let first = true;
    api.override = (call) => {
      if (call.path !== '/api/workspace' || !first) return undefined;
      first = false;
      return reply.promise;
    };
    const sarah = await load('PREPARER');
    await sarah.ui.findByText('My payments');
    await waitFor(() => expect(api.to('/api/workspace')).toHaveLength(1));
    // Sarah navigates while the landing still waits for its first response.
    fireEvent.click(tab(sarah.ui, /^Pending approval/));
    await waitFor(() => expect(sarah.location()).toBe('?tab=pending'));
    reply.release(jsonResponse(workspaceFixture('PREPARER', [correction, pending])));
    await waitFor(() => expect(sarah.client.isFetching()).toBe(0));
    expect(sarah.location()).toBe('?tab=pending');
    await waitFor(() => expect(tab(sarah.ui, /^Pending approval/).getAttribute('aria-current')).toBe('page'));
  });

  it('recovers once when the session expires during the landing request, then lands', async () => {
    const reply = held();
    let first = true;
    let sessions = 0;
    api.override = (call) => {
      if (call.path === '/api/session') {
        sessions += 1;
        return sessions === 1 ? undefined : jsonResponse({ generation: 5, sessionExpired: true });
      }
      if (call.path !== '/api/workspace' || !first) return undefined;
      first = false;
      return reply.promise;
    };
    const sarah = await load('PREPARER');
    await sarah.ui.findByText('My payments');
    await waitFor(() => expect(api.to('/api/workspace')).toHaveLength(1));
    reply.release(jsonResponse({ code: 'SESSION_EXPIRED', message: 'expired' }, 401));
    await sarah.ui.findByText(/previous demo session expired/);
    await waitFor(() => expect(sarah.location()).toBe('?tab=changes'));
    await waitFor(() => expect(sarah.client.isFetching()).toBe(0));
    expect(api.to('/api/session')).toHaveLength(2);
  });
});
