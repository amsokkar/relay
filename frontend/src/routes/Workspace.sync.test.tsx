// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, waitFor, within, type RenderResult } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Perspective } from '@/lib/perspective';
import {
  installDomShims,
  installFakeApi,
  jsonResponse,
  paymentFixture,
  workspaceFixture,
  type FakeApi,
} from '@/test/dom';

/**
 * Session persistence across reloads and cross-tab invalidation (Requirements
 * 4.5-4.8, 9.9), exercised on the real Workspace route. A "tab" is a fresh
 * evaluation of the app modules (module state such as the per-tab perspective
 * is rebuilt exactly as on a page load) with its own QueryClient; the browser
 * storages and the BroadcastChannel are shared, as they are between real tabs.
 */

const realFetch = globalThis.fetch;
let api: FakeApi;
let mounted: RenderResult[] = [];

interface Tab {
  readonly view: RenderResult;
  readonly ui: ReturnType<typeof within>;
  readonly client: QueryClient;
  readonly broadcast: (generation: number) => void;
  readonly location: () => string;
  readonly unmount: () => void;
}

/** Evaluates the app afresh (a page load) and renders the Workspace route at the given URL. */
async function loadTab(perspective: Perspective | null, url = '/'): Promise<Tab> {
  vi.resetModules();
  if (perspective === null) {
    window.sessionStorage.removeItem('relay.perspective');
  } else {
    window.sessionStorage.setItem('relay.perspective', perspective);
  }
  const { default: WorkspaceRoute } = await import('./Workspace');
  const channel = await import('@/lib/workspaceChannel');
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 5_000 } } });
  let search = '';
  function Probe() {
    search = useLocation().search;
    return null;
  }
  const container = document.body.appendChild(document.createElement('div'));
  const view = render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[url]}>
        <Probe />
        <WorkspaceRoute />
      </MemoryRouter>
    </QueryClientProvider>,
    { container },
  );
  mounted.push(view);
  return {
    view,
    ui: within(container),
    client,
    broadcast: channel.broadcastWorkspaceInvalidated,
    location: () => search,
    unmount: () => view.unmount(),
  };
}

const sarahPayments = [
  paymentFixture({ paymentId: 65, status: 'PENDING_APPROVAL', currentRevisionId: 63 }),
  paymentFixture({
    paymentId: 68,
    reference: 'RLY-68',
    status: 'CHANGES_REQUESTED',
    vendorName: 'Summit Electrical',
    vendorCode: 'SUMMIT_ELECTRICAL',
    invoiceNumber: 'INV-3092',
    currentRevisionId: 70,
    dueClassification: 'DUE_TODAY',
    overdue: false,
    latestReviewReason: 'Please verify the invoice amount.',
  }),
];

beforeEach(() => {
  installDomShims();
  window.localStorage.setItem('relay.introSeen', '1');
  api = installFakeApi({
    PREPARER: workspaceFixture('PREPARER', sarahPayments),
    APPROVER: workspaceFixture('APPROVER', sarahPayments),
  });
});

afterEach(() => {
  cleanup();
  for (const view of mounted) view.unmount();
  mounted = [];
  document.body.innerHTML = '';
  globalThis.fetch = realFetch;
  window.sessionStorage.clear();
  window.localStorage.clear();
  vi.restoreAllMocks();
});

const workspaceCalls = () => api.to('/api/workspace');

/**
 * Waits for Sarah's initial landing (I22) to settle: the fixture has corrections, so
 * the view moves to Changes requested and its workspace request has been issued.
 */
async function landingSettled(tab: Tab): Promise<void> {
  await waitFor(() => expect(tab.location()).toBe('?tab=changes'));
  await waitFor(() =>
    expect(
      workspaceCalls().some(
        (c) => c.perspective === 'PREPARER' && new URLSearchParams(c.search).get('status') === 'CHANGES_REQUESTED',
      ),
    ).toBe(true),
  );
  // Settled: no workspace request from the landing is still in flight.
  await waitFor(() => expect(tab.client.isFetching()).toBe(0));
}

/** A tab button in the "Payment views" strip (the summary cards share some labels). */
function tabButton(ui: ReturnType<typeof within>, name: RegExp): HTMLElement {
  return within(ui.getByRole('navigation', { name: 'Payment views' })).getByRole('button', { name });
}

describe('session initialization', () => {
  it('issues exactly one GET /api/session, and no other request before it resolves', async () => {
    const release = api.holdSession();
    const tab = await loadTab('PREPARER');
    await waitFor(() => expect(api.calls.length).toBeGreaterThan(0));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(api.calls.map((c) => c.path)).toEqual(['/api/session']);
    expect(tab.ui.queryByText('My payments')).toBeNull();

    release();
    await tab.ui.findByText('My payments');
    const paths = api.calls.map((c) => c.path);
    expect(paths[0]).toBe('/api/session');
    expect(paths.filter((p) => p === '/api/session')).toHaveLength(1);
    expect(workspaceCalls().length).toBeGreaterThan(0);
  });

  it('does not re-request the session on refetches, perspective switches, or cross-tab signals', async () => {
    const tab = await loadTab('PREPARER');
    await tab.ui.findByText('My payments');
    fireEvent.click(tab.ui.getByRole('button', { name: /^David/ }));
    await tab.ui.findByText('Payments');
    await waitFor(() => expect(workspaceCalls().some((c) => c.perspective === 'APPROVER')).toBe(true));
    tab.broadcast(4);
    await tab.client.invalidateQueries({ queryKey: ['workspace'] });
    expect(api.to('/api/session')).toHaveLength(1);
  });
});

describe('persistence across reloads', () => {
  it('restores the tab perspective from sessionStorage and the view state from the URL', async () => {
    // First load: a new tab opens as David; switch to Sarah and narrow the view.
    const first = await loadTab(null);
    await first.ui.findByText('Payments');
    expect(workspaceCalls()[0].perspective).toBe('APPROVER');
    fireEvent.click(first.ui.getByRole('button', { name: /^Sarah/ }));
    await first.ui.findByText('My payments');
    fireEvent.click(tabButton(first.ui, /^Changes requested/));
    await waitFor(() => expect(first.location()).toBe('?tab=changes'));
    fireEvent.change(first.ui.getByLabelText('Method'), { target: { value: 'ACH' } });
    fireEvent.change(first.ui.getByLabelText('Sort'), { target: { value: 'DUE_FIRST' } });
    await waitFor(() => expect(first.location()).toBe('?tab=changes&rail=ACH&sort=DUE_FIRST'));
    expect(window.sessionStorage.getItem('relay.perspective')).toBe('PREPARER');
    const urlAtReload = `/${first.location()}`;
    first.unmount();

    // Simulated reload: app modules are re-evaluated, sessionStorage and the URL remain.
    api.calls.length = 0;
    const reloaded = await loadTab('PREPARER', urlAtReload);
    await reloaded.ui.findByText('My payments');
    expect(api.calls[0].path).toBe('/api/session');
    expect(api.to('/api/session')).toHaveLength(1);
    const firstWorkspace = workspaceCalls()[0];
    expect(firstWorkspace.perspective).toBe('PREPARER');
    expect(new URLSearchParams(firstWorkspace.search).getAll('status')).toEqual(['CHANGES_REQUESTED']);
    expect(new URLSearchParams(firstWorkspace.search).get('rail')).toBe('ACH');
    expect(new URLSearchParams(firstWorkspace.search).get('sort')).toBe('DUE_FIRST');
    expect(tabButton(reloaded.ui, /^Changes requested/).getAttribute('aria-current')).toBe('page');
    expect((reloaded.ui.getByLabelText('Method') as HTMLSelectElement).value).toBe('ACH');
    expect((reloaded.ui.getByLabelText('Sort') as HTMLSelectElement).value).toBe('DUE_FIRST');
    expect(reloaded.location()).toBe('?tab=changes&rail=ACH&sort=DUE_FIRST');
  });

  it('keeps one session per reload even when the previous load had a different perspective', async () => {
    const david = await loadTab('APPROVER');
    await david.ui.findByText('Payments');
    david.unmount();
    api.calls.length = 0;
    const sarah = await loadTab('PREPARER');
    await sarah.ui.findByText('My payments');
    expect(api.to('/api/session')).toHaveLength(1);
    expect(workspaceCalls().every((c) => c.perspective === 'PREPARER')).toBe(true);
  });
});

describe('cross-tab invalidation', () => {
  it('broadcasts only { type, generation } and never workspace or financial data', async () => {
    const tab = await loadTab('APPROVER');
    await tab.ui.findByText('Payments');
    expect(typeof BroadcastChannel).toBe('function');
    const listener = new BroadcastChannel('relay-workspace');
    const received: unknown[] = [];
    listener.onmessage = (event) => received.push(event.data);
    try {
      tab.broadcast(4);
      await waitFor(() => expect(received).toHaveLength(1));
      expect(received[0]).toEqual({ type: 'workspace-invalidated', generation: 4 });
      expect(Object.keys(received[0] as object).sort()).toEqual(['generation', 'type']);
      expect(JSON.stringify(received[0])).not.toMatch(/\$|amount|balance|payments|92550/i);
    } finally {
      listener.close();
    }
  });

  it("refetches only the receiving tab's perspective-scoped query, with that tab's perspective header", async () => {
    const sarah = await loadTab('PREPARER');
    await sarah.ui.findByText('My payments');
    await landingSettled(sarah);
    // Another perspective's cached entry exists in this client (for example after a role switch).
    const approverKey = ['workspace', 'APPROVER', {}] as const;
    sarah.client.setQueryData(approverKey, workspaceFixture('APPROVER', sarahPayments));
    const before = workspaceCalls().length;

    const sender = new BroadcastChannel('relay-workspace');
    try {
      sender.postMessage({ type: 'workspace-invalidated', generation: 4 });
      await waitFor(() => expect(workspaceCalls().length).toBe(before + 1));
    } finally {
      sender.close();
    }
    const refetch = workspaceCalls()[before];
    expect(refetch.perspective).toBe('PREPARER');
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(workspaceCalls()).toHaveLength(before + 1);
    expect(workspaceCalls().slice(before).every((c) => c.perspective === 'PREPARER')).toBe(true);
    // The other perspective's cache was neither invalidated nor refetched.
    expect(sarah.client.getQueryState(approverKey)?.isInvalidated).toBe(false);
  });

  it('ignores malformed messages that are not the invalidation signal', async () => {
    const tab = await loadTab('PREPARER');
    await tab.ui.findByText('My payments');
    await landingSettled(tab);
    const before = workspaceCalls().length;
    const sender = new BroadcastChannel('relay-workspace');
    try {
      sender.postMessage({ type: 'something-else', generation: 4 });
      sender.postMessage({ type: 'workspace-invalidated', generation: 'four' });
      sender.postMessage('workspace-invalidated');
      await new Promise((resolve) => setTimeout(resolve, 80));
    } finally {
      sender.close();
    }
    expect(workspaceCalls()).toHaveLength(before);
  });

  it("gives each tab its own authorized payload: Sarah's tab and David's tab refresh independently", async () => {
    const sarah = await loadTab('PREPARER');
    await sarah.ui.findByText('My payments');
    await landingSettled(sarah);
    const david = await loadTab('APPROVER');
    await david.ui.findByText('Payments');
    // Each tab has rendered its own role's payload.
    expect(sarah.ui.getByText('Pending approval', { selector: 'small' })).toBeTruthy();
    expect(sarah.ui.queryByText('Awaiting approval')).toBeNull();
    expect(david.ui.getByText('Awaiting approval', { selector: 'small' })).toBeTruthy();
    await david.ui.findByText('$92,550.50');
    expect(sarah.ui.queryByText(/92,550/)).toBeNull();

    // Sarah withdraws a payment elsewhere: the next payloads show 2 pending requests for David.
    api.serve(
      'APPROVER',
      workspaceFixture('APPROVER', sarahPayments, {
        approverSummary: {
          ...workspaceFixture('APPROVER', []).approverSummary!,
          pendingObligationsTotal: 42525.5,
          pendingCount: 2,
        },
      }),
    );
    api.serve(
      'PREPARER',
      workspaceFixture('PREPARER', sarahPayments, {
        statusCounts: { ...workspaceFixture('PREPARER', []).statusCounts, PENDING_APPROVAL: 2, WITHDRAWN: 3 },
      }),
    );
    const callsBefore = workspaceCalls().length;
    sarah.broadcast(4); // Sarah's tab acted; David's tab receives the signal.

    await david.ui.findByText('$42,525.50');
    expect(david.ui.getByText('2 requests including fees')).toBeTruthy();
    const refetched = workspaceCalls().slice(callsBefore);
    expect(refetched.length).toBeGreaterThan(0);
    // David's refetch used David's perspective and received David's payload; Sarah's tab saw no financials.
    expect(refetched.every((c) => c.perspective === 'APPROVER')).toBe(true);
    expect(sarah.ui.queryByText(/42,525/)).toBeNull();
    expect(sarah.ui.queryByText('Awaiting approval')).toBeNull();

    // And the other way around: David acts, Sarah's tab refetches under her own header.
    const beforeSarah = workspaceCalls().length;
    david.broadcast(4);
    await waitFor(() => expect(workspaceCalls().length).toBeGreaterThan(beforeSarah));
    await waitFor(() => expect(tabButton(sarah.ui, /^Pending approval/).textContent).toContain('2'));
    expect(workspaceCalls().slice(beforeSarah).every((c) => c.perspective === 'PREPARER')).toBe(true);
  });
});

describe('withdrawal from the route', () => {
  it('sends the revision captured when the dialog opened, even after a cross-tab refresh brings a newer one', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/withdraw'
        ? jsonResponse({ paymentId: 65, status: 'WITHDRAWN', vendorName: 'Pacific Equipment' })
        : undefined;
    const tab = await loadTab('PREPARER', '/?tab=pending');
    await tab.ui.findByRole('heading', { name: 'Pacific Equipment' });
    expect(tab.ui.getByText('RLY-65 · v1')).toBeTruthy();
    fireEvent.click(await tab.ui.findByRole('button', { name: 'Withdraw request' }));
    await tab.ui.findByRole('heading', { name: 'Withdraw request?' });

    // Meanwhile payment 65 is revised elsewhere: the live list now carries revision 99.
    api.serve(
      'PREPARER',
      workspaceFixture('PREPARER', [
        paymentFixture({ paymentId: 65, currentRevisionId: 99, revisionNumber: 2 }),
        sarahPayments[1],
      ]),
    );
    const before = workspaceCalls().length;
    const sender = new BroadcastChannel('relay-workspace');
    sender.postMessage({ type: 'workspace-invalidated', generation: 4 });
    sender.close();
    await waitFor(() => expect(workspaceCalls().length).toBeGreaterThan(before));

    // Wait for the refreshed payment, not just the start of the workspace request.
    await tab.ui.findByText('RLY-65 · v2');
    const refreshed = tab.client.getQueryData<ReturnType<typeof workspaceFixture>>([
      'workspace', 'PREPARER', { status: ['PENDING_APPROVAL'] },
    ]);
    expect(refreshed?.payments.find((p) => p.paymentId === 65)?.currentRevisionId).toBe(99);

    const dialog = tab.ui.getByRole('heading', { name: 'Withdraw request?' }).closest('dialog') as HTMLElement;
    fireEvent.click(within(dialog).getByRole('button', { name: 'Withdraw request' }));
    await waitFor(() => expect(api.to('/api/payments/65/withdraw')).toHaveLength(1));
    const sent = api.to('/api/payments/65/withdraw')[0];
    expect(sent.body).toMatchObject({ revisionId: 63, generation: 4 });
    expect(sent.perspective).toBe('PREPARER');
    expect(sent.idempotencyKey).toBeTruthy();
  });
});

describe('approval from the route (David)', () => {
  const pendingFor = (over: Partial<ReturnType<typeof paymentFixture>> = {}) =>
    paymentFixture({ paymentId: 65, currentRevisionId: 63, projectedAvailableBalance: 34975, affordable: true, ...over });
  const openApprove = async (tab: Tab) => {
    await tab.ui.findByRole('button', { name: 'Approve & send' });
    fireEvent.click(tab.ui.getByRole('button', { name: 'Approve & send' }));
    await tab.ui.findByRole('heading', { name: 'Approve & send?' });
    return tab.ui.getByRole('heading', { name: 'Approve & send?' }).closest('dialog') as HTMLElement;
  };
  beforeEach(() => {
    api.serve('APPROVER', workspaceFixture('APPROVER', [pendingFor()]));
  });

  it('states finality, pins the opened revision, and does not rebind when the workspace refetches', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/review'
        ? jsonResponse({ paymentId: 65, status: 'PROCESSING', vendorName: 'Pacific Equipment' })
        : undefined;
    const tab = await loadTab('APPROVER');
    const dialog = await openApprove(tab);
    expect(dialog.textContent).toContain('Approved payments cannot be withdrawn or canceled.');
    expect(dialog.textContent).toContain('PE-2024-0142 · Wire · v1');
    expect(dialog.textContent).toContain('$34,975.00');
    // The payment is revised elsewhere: the live data now carries revision 99 with other figures.
    api.serve(
      'APPROVER',
      workspaceFixture('APPROVER', [
        pendingFor({ currentRevisionId: 99, revisionNumber: 2, projectedAvailableBalance: 1, amount: 1 }),
      ]),
    );
    const before = workspaceCalls().length;
    const sender = new BroadcastChannel('relay-workspace');
    sender.postMessage({ type: 'workspace-invalidated', generation: 4 });
    sender.close();
    await waitFor(() => expect(workspaceCalls().length).toBeGreaterThan(before));
    expect(dialog.textContent).toContain('v1');
    expect(dialog.textContent).toContain('$34,975.00');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Approve & send' }));
    await waitFor(() => expect(api.to('/api/payments/65/review')).toHaveLength(1));
    const sent = api.to('/api/payments/65/review')[0];
    expect(sent.body).toMatchObject({ action: 'APPROVE', revisionId: 63, generation: 4 });
    expect(sent.idempotencyKey).toBeTruthy();
    await tab.ui.findByText('Pacific Equipment · Processing');
  });

  it('names the declined payment for David only, and clears it for Sarah', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/review'
        ? jsonResponse(
            {
              code: 'INSUFFICIENT_FUNDS',
              message: 'x',
              details: { availableBalance: '1.00', totalCommitment: '50025.00', shortfall: '7550.50' },
            },
            409,
          )
        : undefined;
    const tab = await loadTab('APPROVER');
    const dialog = await openApprove(tab);
    fireEvent.click(within(dialog).getByRole('button', { name: 'Approve & send' }));
    const alert = await tab.ui.findByText(
      /was not approved\. Additional funds needed \$7,550\.50\. It remains pending approval\./,
    );
    expect(alert.textContent).toContain('Pacific Equipment');
    fireEvent.click(tab.ui.getByRole('button', { name: /^Sarah/ }));
    await tab.ui.findByText('My payments');
    expect(document.body.textContent).not.toMatch(/not approved|Additional funds/);
  });

  it('disables Approve & send when the API says the payment is not affordable', async () => {
    api.serve(
      'APPROVER',
      workspaceFixture('APPROVER', [pendingFor({ affordable: false, projectedAvailableBalance: -7550.5 })]),
    );
    const tab = await loadTab('APPROVER');
    const button = (await tab.ui.findByRole('button', { name: 'Approve & send' })) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
    await tab.ui.findByText('Additional funds needed');
    expect(tab.ui.getByText('Leave pending until funds arrive.')).toBeTruthy();
    expect(document.querySelector('.impact.short')).not.toBeNull();
  });
});

describe('Demo scenarios and guide per role', () => {
  it('offers the deposit to David, posts it once, and never renders for Sarah', async () => {
    api.override = (call) =>
      call.path === '/api/demo/deposit' ? jsonResponse({ posted: true, outcomeCode: 'DEPOSIT_POSTED' }) : undefined;
    const tab = await loadTab('APPROVER');
    fireEvent.click(await tab.ui.findByRole('button', { name: 'Demo scenarios' }));
    const panel = (await tab.ui.findByRole('heading', { name: 'Demo scenarios' })).closest('dialog') as HTMLElement;
    expect(within(panel).getByText('Incoming deposit')).toBeTruthy();
    const post = within(panel).getByRole('button', { name: 'Post $40,000 deposit' });
    fireEvent.click(post);
    fireEvent.click(post);
    await within(panel).findByText('✓ $40,000 posted');
    expect(api.to('/api/demo/deposit')).toHaveLength(1);
    expect(api.to('/api/demo/deposit')[0].body).toMatchObject({ generation: 4 });
    fireEvent.click(tab.ui.getByRole('button', { name: /^Sarah/ }));
    await tab.ui.findByText('My payments');
    expect(tab.ui.queryByRole('button', { name: 'Demo scenarios' })).toBeNull();
    expect(api.to('/api/demo/deposit')).toHaveLength(1);
  });

  it("shows David the starting scenario from the API and keeps Sarah's guide free of financial text", async () => {
    window.localStorage.removeItem('relay.introSeen');
    const david = await loadTab('APPROVER');
    const guide = (await david.ui.findByText('Starting scenario')).closest('dialog') as HTMLElement;
    expect(guide.textContent).toContain('$92,550.50');
    expect(guide.textContent).toContain('$85,000.00');
    expect(guide.textContent).toContain('Open Demo scenarios');
    expect(guide.textContent).toContain('lost confirmation');
    expect(guide.textContent).toContain('Review requests, check funds and approve payments.');
    expect(guide.textContent).not.toContain('Your side as David');
    expect(guide.textContent!.indexOf('Starting scenario')).toBeLessThan(guide.textContent!.indexOf('David Chen'));
    cleanup();
    document.body.innerHTML = '';
    const sarah = await loadTab('PREPARER');
    const sarahGuide = (await sarah.ui.findByText('Which payments can wait?')).closest('dialog') as HTMLElement;
    expect(sarahGuide.textContent).not.toMatch(/\$|balance|deposit|Starting scenario/i);
  });
});

/** A reply the test releases by hand, to settle a request after the user has moved on. */
function heldReply() {
  let release: (response: Response) => void = () => undefined;
  const promise = new Promise<Response>((resolve) => {
    release = resolve;
  });
  return { promise, release };
}
const toastText = () => document.getElementById('toast')?.textContent ?? '';

describe('obsolete callbacks after a role switch', () => {
  it('shows Sarah nothing financial when David\'s delayed deposit resolves after the switch', async () => {
    const reply = heldReply();
    api.override = (call) => (call.path === '/api/demo/deposit' ? reply.promise : undefined);
    const tab = await loadTab('APPROVER');
    fireEvent.click(await tab.ui.findByRole('button', { name: 'Demo scenarios' }));
    const panel = (await tab.ui.findByRole('heading', { name: 'Demo scenarios' })).closest('dialog') as HTMLElement;
    fireEvent.click(within(panel).getByRole('button', { name: 'Post $40,000 deposit' }));
    await waitFor(() => expect(api.to('/api/demo/deposit')).toHaveLength(1));
    fireEvent.click(within(panel).getByRole('button', { name: 'Close' }));
    fireEvent.click(tab.ui.getByRole('button', { name: /^Sarah/ }));
    await tab.ui.findByText('My payments');
    reply.release(jsonResponse({ posted: true, outcomeCode: 'DEPOSIT_POSTED' }));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(toastText()).toBe('');
    expect(document.body.textContent).not.toMatch(/deposit posted|\$40,000\.00/i);
  });

  it('shows Sarah no approval outcome when David\'s delayed approval resolves after the switch', async () => {
    const reply = heldReply();
    api.override = (call) => (call.path === '/api/payments/65/review' ? reply.promise : undefined);
    api.serve(
      'APPROVER',
      workspaceFixture('APPROVER', [paymentFixture({ projectedAvailableBalance: 34975, affordable: true })]),
    );
    const tab = await loadTab('APPROVER');
    fireEvent.click(await tab.ui.findByRole('button', { name: 'Approve & send' }));
    const dialog = (await tab.ui.findByRole('heading', { name: 'Approve & send?' })).closest('dialog') as HTMLElement;
    fireEvent.click(within(dialog).getByRole('button', { name: 'Approve & send' }));
    await waitFor(() => expect(api.to('/api/payments/65/review')).toHaveLength(1));
    fireEvent.click(tab.ui.getByRole('button', { name: /^Sarah/ }));
    await tab.ui.findByText('My payments');
    reply.release(jsonResponse({ paymentId: 65, status: 'PROCESSING', vendorName: 'Pacific Equipment' }));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(toastText()).toBe('');
    expect(document.body.textContent).not.toMatch(/Pacific Equipment · Processing|not approved/);
  });
});

describe('generation capture', () => {
  it('keeps New payment disabled until the workspace has loaded', async () => {
    const reply = heldReply();
    api.override = (call) => (call.path === '/api/workspace' ? reply.promise : undefined);
    const tab = await loadTab('PREPARER');
    const button = (await tab.ui.findByRole('button', { name: /New payment/ })) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
    await waitFor(() => expect(workspaceCalls()).toHaveLength(1));
    // Only hold the initial read. The Changes requested query needs its own response.
    api.override = undefined;
    reply.release(jsonResponse(workspaceFixture('PREPARER', sarahPayments)));
    await landingSettled(tab);
    await waitFor(() => expect(button.disabled).toBe(false));
  });
});

describe('session recovery', () => {
  it('re-initialises once on SESSION_EXPIRED (even for concurrent failures) and shows the expiry notice', async () => {
    const gate = heldReply();
    // Count only requests after Sarah's initial landing (I22) has settled.
    let armed = false;
    let workspaceCount = 0;
    let sessionCount = 0;
    api.override = (call) => {
      if (call.path === '/api/session') {
        sessionCount += 1;
        return sessionCount === 1 ? undefined : jsonResponse({ generation: 5, sessionExpired: true });
      }
      if (call.path === '/api/workspace' && armed) {
        workspaceCount += 1;
        if (workspaceCount === 1 || workspaceCount === 2) {
          return gate.promise.then((response) => response.clone());
        }
      }
      return undefined;
    };
    const tab = await loadTab('PREPARER');
    await tab.ui.findByText('My payments');
    await landingSettled(tab);
    await waitFor(() => expect(tab.ui.queryAllByText('Pacific Equipment').length).toBeGreaterThan(0));
    armed = true;
    const sender = new BroadcastChannel('relay-workspace');
    sender.postMessage({ type: 'workspace-invalidated', generation: 4 });
    await waitFor(() => expect(workspaceCount).toBe(1));
    sender.postMessage({ type: 'workspace-invalidated', generation: 4 });
    sender.close();
    await waitFor(() => expect(workspaceCount).toBe(2));
    gate.release(jsonResponse({ code: 'SESSION_EXPIRED', message: 'expired' }, 401));
    await tab.ui.findByText(/previous demo session expired/);
    await waitFor(() => expect(workspaceCount).toBeGreaterThanOrEqual(3));
    expect(api.to('/api/session')).toHaveLength(2);
  });
});

describe('replayed commands', () => {
  it('announces the payment\'s present state, not the stored original status', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/review'
        ? jsonResponse({
            paymentId: 65,
            status: 'PROCESSING',
            vendorName: 'Pacific Equipment',
            replayed: true,
            current: paymentFixture({ status: 'FAILED' }),
          })
        : undefined;
    api.serve(
      'APPROVER',
      workspaceFixture('APPROVER', [paymentFixture({ projectedAvailableBalance: 34975, affordable: true })]),
    );
    const tab = await loadTab('APPROVER');
    fireEvent.click(await tab.ui.findByRole('button', { name: 'Approve & send' }));
    const dialog = (await tab.ui.findByRole('heading', { name: 'Approve & send?' })).closest('dialog') as HTMLElement;
    fireEvent.click(within(dialog).getByRole('button', { name: 'Approve & send' }));
    await waitFor(() => expect(toastText()).toBe('Pacific Equipment · Failed'));
  });
});
