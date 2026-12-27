// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, waitFor, within, type RenderResult } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Perspective } from '@/lib/perspective';
import { processingTransitions } from '@/lib/payments';
import type { ApproverSummary, Payment, Workspace } from '@/lib/types';
import {
  SEED_STATUS_COUNTS,
  installDomShims,
  installFakeApi,
  jsonResponse,
  paymentFixture,
  workspaceFixture,
  type FakeApi,
  type RecordedCall,
} from '@/test/dom';

/**
 * Processing UX and synchronization (Requirements 3.9, 7.6, 9.7, 9.11-9.12,
 * 11.6) on the real Workspace route: polling only while processing, the
 * transition toast, generation on every mutation, Check payment status, the
 * Demo scenarios panel and its reset, and the session-expiry notice.
 */
const realFetch = globalThis.fetch;
let api: FakeApi;
let mounted: RenderResult[] = [];

async function loadTab(perspective: Perspective) {
  vi.resetModules();
  window.sessionStorage.setItem('relay.perspective', perspective);
  const { default: WorkspaceRoute } = await import('./Workspace');
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 5_000 } } });
  const container = document.body.appendChild(document.createElement('div'));
  const view = render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/']}>
        <WorkspaceRoute />
      </MemoryRouter>
    </QueryClientProvider>,
    { container },
  );
  mounted.push(view);
  return within(container);
}

function david(
  payments: Payment[],
  counts: Partial<Workspace['statusCounts']> = {},
  summary: Partial<ApproverSummary> = {},
  over: Partial<Workspace> = {},
): Workspace {
  const base = workspaceFixture('APPROVER', payments, {
    statusCounts: { ...SEED_STATUS_COUNTS, ...counts },
    ...over,
  });
  return { ...base, approverSummary: { ...base.approverSummary!, nextOutcome: 'NORMAL', ...summary } };
}

const processing = paymentFixture({ paymentId: 70, reference: 'RLY-70', status: 'PROCESSING' });
const uncertain = paymentFixture({ paymentId: 70, reference: 'RLY-70', status: 'UNCERTAIN' });
const otherUncertain = paymentFixture({
  paymentId: 71,
  reference: 'RLY-71',
  status: 'UNCERTAIN',
  vendorName: 'Summit Electrical',
  invoiceNumber: 'INV-71',
});

const posts = () => api.calls.filter((c) => c.method === 'POST');
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

beforeEach(() => {
  installDomShims();
  window.localStorage.setItem('relay.introSeen', '1');
  api = installFakeApi({ APPROVER: david([paymentFixture()]) });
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

describe('polling and transition toast', () => {
  it('does not poll when nothing is processing', async () => {
    const ui = await loadTab('APPROVER');
    await ui.findByText('Payments');
    const before = api.to('/api/workspace').length;
    await sleep(1800);
    expect(api.to('/api/workspace').length).toBe(before);
  });

  it('polls while a payment is processing, announces the completion once, then stops', async () => {
    api.serve('APPROVER', david([processing], { PROCESSING: 1 }));
    const ui = await loadTab('APPROVER');
    await ui.findAllByText('Processing');
    await waitFor(() => expect(api.to('/api/workspace').length).toBeGreaterThanOrEqual(2), { timeout: 4000 });
    api.serve('APPROVER', david([{ ...processing, status: 'COMPLETED' }]));
    await waitFor(() => expect(document.getElementById('toast')?.textContent).toBe('Pacific Equipment · Completed'), {
      timeout: 4000,
    });
    const after = api.to('/api/workspace').length;
    await sleep(1800);
    expect(api.to('/api/workspace').length).toBe(after);
  }, 15000);

  it('reports each payment that left PROCESSING exactly once', () => {
    const seen = new Map([[70, { status: 'PROCESSING' as const, vendorName: 'Pacific Equipment' }]]);
    const first = processingTransitions(seen, new Map([[70, 'UNCERTAIN' as const]]));
    expect(first).toEqual([{ paymentId: 70, vendorName: 'Pacific Equipment', status: 'UNCERTAIN' }]);
    // The next fetch is compared against only the still-processing payments.
    expect(processingTransitions(new Map(), new Map([[70, 'UNCERTAIN' as const]]))).toEqual([]);
  });
});

describe('Confirmation pending and Check payment status', () => {
  it('David sees the warning and Check payment status bound to the payment captured at open', async () => {
    api.serve('APPROVER', david([uncertain, otherUncertain], { UNCERTAIN: 2 }));
    api.override = (call: RecordedCall) =>
      call.path === '/api/payments/70/verify'
        ? jsonResponse({ paymentId: 70, status: 'COMPLETED', vendorName: 'Pacific Equipment' })
        : undefined;
    const ui = await loadTab('APPROVER');
    await ui.findByText(/Funds remain reserved\. Check the original payment status/);
    fireEvent.click(ui.getByRole('button', { name: 'Check payment status' }));
    const dialog = within(ui.getByRole('dialog'));
    expect(dialog.getByText('Retrieve the original payment result without sending another payment.')).toBeTruthy();
    // Selection moves while the dialog is open; the dialog stays on RLY-70.
    fireEvent.click(ui.getAllByText('Summit Electrical')[0]);
    fireEvent.click(dialog.getByRole('button', { name: 'Check payment status' }));
    await waitFor(() => expect(posts()).toHaveLength(1));
    expect(posts()[0].path).toBe('/api/payments/70/verify');
    expect(posts()[0].body).toEqual({ generation: 4 });
    expect(posts()[0].idempotencyKey).toBeTruthy();
    await waitFor(() => expect(document.getElementById('toast')?.textContent).toBe('Pacific Equipment · Completed'));
  });

  it('shows Sarah the role-safe warning with no action and no financial figures from the simulator', async () => {
    api.serve('PREPARER', workspaceFixture('PREPARER', [uncertain]));
    const ui = await loadTab('PREPARER');
    await ui.findByText(/David can check the payment status\./);
    expect(ui.queryByRole('button', { name: 'Check payment status' })).toBeNull();
    expect(ui.queryByText(/Funds remain reserved/)).toBeNull();
    expect(ui.queryByRole('button', { name: 'Demo scenarios' })).toBeNull();
  });

  it('explains a STALE_WORKSPACE refusal, names the payment, and applies nothing', async () => {
    api.serve('APPROVER', david([uncertain], { UNCERTAIN: 1 }));
    api.override = (call: RecordedCall) =>
      call.path === '/api/payments/70/verify'
        ? jsonResponse({ code: 'STALE_WORKSPACE', message: 'x', details: { currentGeneration: 5 } }, 409)
        : undefined;
    const ui = await loadTab('APPROVER');
    await ui.findByText(/Funds remain reserved/);
    fireEvent.click(ui.getByRole('button', { name: 'Check payment status' }));
    fireEvent.click(within(ui.getByRole('dialog')).getByRole('button', { name: 'Check payment status' }));
    const alert = await ui.findByText(/Pacific Equipment · RLY-70: Check payment status was not applied\./);
    expect(alert.textContent).toContain('The demo was reset in another tab.');
    expect(ui.queryByRole('dialog')).toBeNull();
  });
});

describe('Demo scenarios panel', () => {
  it('applies the chosen mode with the captured generation, and Cancel changes nothing', async () => {
    api.override = (call: RecordedCall) =>
      call.path === '/api/demo/outcome-control' ? jsonResponse({ nextOutcome: 'FAILURE' }) : undefined;
    const ui = await loadTab('APPROVER');
    fireEvent.click(await ui.findByRole('button', { name: 'Demo scenarios' }));
    let panel = within(ui.getByRole('dialog'));
    expect((panel.getByLabelText(/Normal processing/) as HTMLInputElement).checked).toBe(true);
    fireEvent.click(panel.getByLabelText(/Payment failure/));
    fireEvent.click(panel.getByRole('button', { name: 'Cancel' }));
    expect(posts()).toHaveLength(0);
    fireEvent.click(ui.getByRole('button', { name: 'Demo scenarios' }));
    panel = within(ui.getByRole('dialog'));
    fireEvent.click(panel.getByLabelText(/Lost confirmation · Payment failed/));
    fireEvent.click(panel.getByRole('button', { name: 'Apply to next approval' }));
    await waitFor(() => expect(posts()).toHaveLength(1));
    expect(posts()[0].path).toBe('/api/demo/outcome-control');
    expect(posts()[0].body).toEqual({ mode: 'UNCERTAIN_FAILURE', generation: 4 });
  });

  it('shows the scenario note when the next outcome is not normal, preselecting it from Change', async () => {
    api.serve('APPROVER', david([paymentFixture()], {}, { nextOutcome: 'UNCERTAIN_SUCCESS' }));
    const ui = await loadTab('APPROVER');
    await ui.findByText(/Demo scenario set for the next approval · Lost confirmation/);
    fireEvent.click(ui.getByRole('button', { name: 'Change' }));
    const panel = within(ui.getByRole('dialog'));
    expect((panel.getByLabelText(/Lost confirmation · Payment succeeded/) as HTMLInputElement).checked).toBe(true);
  });

  it('shows predetermined results only inside the panel', async () => {
    api.serve(
      'APPROVER',
      david([uncertain], { UNCERTAIN: 1 }, {}, { demo: { pendingResolutions: [{ paymentId: 70, resolution: 'SUCCESS' }] } }),
    );
    const ui = await loadTab('APPROVER');
    await ui.findByText(/Funds remain reserved/);
    expect(document.body.textContent).not.toContain('will confirm as');
    fireEvent.click(ui.getByRole('button', { name: 'Demo scenarios' }));
    expect(within(ui.getByRole('dialog')).getByText('RLY-70 · will confirm as Completed')).toBeTruthy();
  });

  it('requires confirmation to reset, then clears selection and the dialogs', async () => {
    api.override = (call: RecordedCall) =>
      call.path === '/api/demo/reset' ? jsonResponse({ generation: 5 }) : undefined;
    const ui = await loadTab('APPROVER');
    fireEvent.click(await ui.findByRole('button', { name: 'Demo scenarios' }));
    fireEvent.click(within(ui.getByRole('dialog')).getByRole('button', { name: 'Reset demo' }));
    expect(ui.getByText('Reset demo?')).toBeTruthy();
    expect(posts()).toHaveLength(0);
    api.serve('APPROVER', { ...david([paymentFixture()]), sessionGeneration: 5 });
    const confirm = ui.getAllByRole('button', { name: 'Reset demo' }).at(-1)!;
    fireEvent.click(confirm);
    await waitFor(() => expect(posts()).toHaveLength(1));
    expect(posts()[0].path).toBe('/api/demo/reset');
    expect(posts()[0].body).toEqual({ generation: 4 });
    await waitFor(() => expect(ui.queryByRole('dialog')).toBeNull());
    expect(document.getElementById('toast')?.textContent).toBe('Demo reset');
  });
});

describe('session expiry notice', () => {
  it('renders when the session was replaced, and can be dismissed', async () => {
    api.override = (call: RecordedCall) =>
      call.path === '/api/session'
        ? jsonResponse({ generation: 1, sessionExpired: true })
        : undefined;
    const ui = await loadTab('APPROVER');
    await ui.findByText(
      'Your previous demo session expired after 24 hours of inactivity. A fresh workspace has been started.',
    );
    fireEvent.click(ui.getByRole('button', { name: 'Dismiss' }));
    expect(ui.queryByText(/expired after 24 hours/)).toBeNull();
  });

  it('is absent for a normal session', async () => {
    const ui = await loadTab('APPROVER');
    await ui.findByText('Payments');
    expect(ui.queryByText(/expired after 24 hours/)).toBeNull();
  });
});
