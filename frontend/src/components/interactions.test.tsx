// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createMutationContext } from '@/lib/operationKeys';
import { setPerspective } from '@/lib/perspective';
import type { FormDialog, WithdrawDialog } from '@/lib/uiState';
import {
  installDomShims,
  installFakeApi,
  jsonResponse,
  paymentFixture,
  workspaceFixture,
  type FakeApi,
  type RecordedCall,
} from '@/test/dom';
import { ActionDialog } from './ActionDialog';
import { PaymentForm } from './PaymentForm';

/**
 * Resubmission and withdrawal interactions (Requirements 1.10-1.13, 2.7-2.9, 3.3,
 * 3.14, 3.15), exercised on the real components with a recording fake API.
 */

const realFetch = globalThis.fetch;
let api: FakeApi;

function renderWithClient(ui: React.ReactElement) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={client}>{ui}</QueryClientProvider>);
}

beforeEach(() => {
  installDomShims();
  setPerspective('PREPARER');
  api = installFakeApi({
    PREPARER: workspaceFixture('PREPARER', [
      paymentFixture({ paymentId: 66, reference: 'RLY-66', currentRevisionId: 64, invoiceNumber: 'PE-2024-0142-B' }),
    ]),
  });
});

afterEach(() => {
  cleanup();
  globalThis.fetch = realFetch;
  window.sessionStorage.clear();
  vi.restoreAllMocks();
});

function changesRequested() {
  return paymentFixture({
    paymentId: 65,
    status: 'CHANGES_REQUESTED',
    currentRevisionId: 63,
    revisionNumber: 1,
    latestReviewReason: 'Please verify the amount.',
  });
}

function editDialog(generation = 4): FormDialog {
  return {
    kind: 'form',
    paymentId: 65,
    baseRevisionId: 63,
    payment: changesRequested(),
    context: createMutationContext(generation),
  };
}

async function openedForm(dialog: FormDialog) {
  const view = renderWithClient(
    <PaymentForm
      dialog={dialog}
      businessDate="2026-12-26"
      zone="America/Los_Angeles"
      onClose={() => undefined}
      onSuccess={() => undefined}
      onStale={() => undefined}
    />,
  );
  // Vendors load into the select before the form can be submitted.
  await waitFor(() => expect(screen.getByRole('option', { name: 'Pacific Equipment' })).toBeTruthy());
  return view;
}

function invoiceInput(): HTMLInputElement {
  return document.querySelector('input[name="invoice"]') as HTMLInputElement;
}

function setInvoice(value: string) {
  fireEvent.change(invoiceInput(), { target: { value } });
}

function clickButton(name: RegExp | string) {
  fireEvent.click(screen.getByRole('button', { name }));
}

const warning = { paymentId: 66, vendorName: 'Pacific Equipment', invoiceNumber: 'PE-2024-0142-B', status: 'PENDING_APPROVAL' as const };

const revisionCalls = (): RecordedCall[] => api.to('/api/payments/65/revisions');

describe('resubmission (edit form)', () => {
  it('sends excludePaymentId to the duplicate preflight and baseRevisionId with the resubmission', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/revisions'
        ? jsonResponse({ paymentId: 65, status: 'PENDING_APPROVAL', vendorName: 'Pacific Equipment' })
        : undefined;
    const onSuccess = vi.fn();
    renderWithClient(
      <PaymentForm
        dialog={editDialog(4)}
        businessDate="2026-12-26"
        zone="America/Los_Angeles"
        onClose={() => undefined}
        onSuccess={onSuccess}
        onStale={() => undefined}
      />,
    );
    await waitFor(() => expect(screen.getByRole('option', { name: 'Pacific Equipment' })).toBeTruthy());
    expect(screen.getByText(/Version 1 → Version 2/)).toBeTruthy();
    setInvoice('PE-2024-0142-FIXED');
    clickButton(/Resubmit for approval/);

    await waitFor(() => expect(onSuccess).toHaveBeenCalledTimes(1));
    const preflight = api.to('/api/payments/duplicate-check');
    expect(preflight).toHaveLength(1);
    expect(preflight[0].body).toMatchObject({ invoiceNumber: 'PE-2024-0142-FIXED', excludePaymentId: 65 });
    expect(revisionCalls()).toHaveLength(1);
    const sent = revisionCalls()[0];
    expect(sent.method).toBe('POST');
    expect(sent.perspective).toBe('PREPARER');
    expect(sent.idempotencyKey).toBeTruthy();
    expect(sent.body).toMatchObject({
      baseRevisionId: 63,
      invoiceNumber: 'PE-2024-0142-FIXED',
      vendorCode: 'PACIFIC_EQUIPMENT',
      generation: 4,
    });
    // The preflight is read-only: no mutation went to the submission endpoint.
    expect(api.to('/api/payments')).toHaveLength(0);
  });

  it('keeps every entered value through duplicate inspection and Go back', async () => {
    api.duplicates = [warning];
    await openedForm(editDialog());
    setInvoice('PE-2024-0142-B');
    fireEvent.change(document.querySelector('input[name="amount"]') as HTMLInputElement, { target: { value: '51234.56' } });
    fireEvent.change(document.querySelector('input[name="note"]') as HTMLInputElement, { target: { value: 'Corrected per PO' } });
    fireEvent.change(document.querySelector('select[name="rail"]') as HTMLSelectElement, { target: { value: 'ACH' } });
    clickButton(/Resubmit for approval/);

    await screen.findByRole('heading', { name: 'Possible duplicate payment' });
    expect(screen.getByText('RLY-66')).toBeTruthy();
    clickButton('Go back');

    await screen.findByRole('heading', { name: /Edit & resubmit payment/ });
    expect(invoiceInput().value).toBe('PE-2024-0142-B');
    expect((document.querySelector('input[name="amount"]') as HTMLInputElement).value).toBe('51234.56');
    expect((document.querySelector('input[name="note"]') as HTMLInputElement).value).toBe('Corrected per PO');
    expect((document.querySelector('select[name="rail"]') as HTMLSelectElement).value).toBe('ACH');
    expect((document.querySelector('select[name="vendor"]') as HTMLSelectElement).value).toBe('PACIFIC_EQUIPMENT');
    // Go back sends nothing but the read-only preflight.
    expect(revisionCalls()).toHaveLength(0);
  });

  it('reuses one operation identity across Go back, Submit anyway, and an unresolved retry', async () => {
    api.duplicates = [warning];
    let failures = 3; // one full transport attempt sequence (1 try + 2 retries)
    api.override = (call) => {
      if (call.path !== '/api/payments/65/revisions') return undefined;
      if (failures > 0) {
        failures -= 1;
        throw new TypeError('Failed to fetch');
      }
      return jsonResponse({ paymentId: 65, status: 'PENDING_APPROVAL', vendorName: 'Pacific Equipment' });
    };
    const onSuccess = vi.fn();
    renderWithClient(
      <PaymentForm
        dialog={editDialog(4)}
        businessDate="2026-12-26"
        zone="America/Los_Angeles"
        onClose={() => undefined}
        onSuccess={onSuccess}
        onStale={() => undefined}
      />,
    );
    await waitFor(() => expect(screen.getByRole('option', { name: 'Pacific Equipment' })).toBeTruthy());
    setInvoice('PE-2024-0142-B');
    clickButton(/Resubmit for approval/);
    await screen.findByRole('heading', { name: 'Possible duplicate payment' });
    clickButton('Go back');
    await screen.findByRole('heading', { name: /Edit & resubmit payment/ });
    clickButton(/Resubmit for approval/);
    await screen.findByRole('heading', { name: 'Possible duplicate payment' });

    // First Submit anyway: every transport attempt fails; the action stays unresolved.
    clickButton('Submit anyway');
    await waitFor(() => expect(revisionCalls()).toHaveLength(3));
    await screen.findByRole('alert');
    expect(onSuccess).not.toHaveBeenCalled();

    // The retry of the same submission reuses the ORIGINAL key and generation, then succeeds.
    clickButton('Submit anyway');
    await waitFor(() => expect(onSuccess).toHaveBeenCalledTimes(1));
    expect(revisionCalls()).toHaveLength(4);
    const keys = new Set(revisionCalls().map((call) => call.idempotencyKey));
    expect(keys.size).toBe(1);
    expect([...keys][0]).toBeTruthy();
    for (const call of revisionCalls()) {
      expect(call.body).toMatchObject({ baseRevisionId: 63, generation: 4, invoiceNumber: 'PE-2024-0142-B' });
    }
    // Both preflights excluded the payment being corrected.
    expect(api.to('/api/payments/duplicate-check').map((c) => c.body?.excludePaymentId)).toEqual([65, 65]);
  });

  it('uses a fresh operation key for a newly opened form after an unresolved failure', async () => {
    api.override = (call) => {
      if (call.path !== '/api/payments') return undefined;
      throw new TypeError('Failed to fetch');
    };
    const newDialog = (): FormDialog => ({
      kind: 'form',
      paymentId: null,
      baseRevisionId: null,
      payment: null,
      context: createMutationContext(4),
    });
    const fill = () => {
      fireEvent.change(document.querySelector('select[name="vendor"]') as HTMLSelectElement, {
        target: { value: 'PACIFIC_EQUIPMENT' },
      });
      setInvoice('NEW-1');
      fireEvent.change(document.querySelector('input[name="amount"]') as HTMLInputElement, { target: { value: '100.00' } });
    };

    const first = await openedForm(newDialog());
    fill();
    clickButton(/Submit for approval/);
    await waitFor(() => expect(api.to('/api/payments')).toHaveLength(3));
    await screen.findByRole('alert');
    // Retrying the SAME form reuses the original key.
    clickButton(/Submit for approval/);
    await waitFor(() => expect(api.to('/api/payments')).toHaveLength(6));
    const original = new Set(api.to('/api/payments').map((c) => c.idempotencyKey));
    expect(original.size).toBe(1);

    // A deliberately new form is a new action with a new key.
    first.unmount();
    await openedForm(newDialog());
    fill();
    clickButton(/Submit for approval/);
    await waitFor(() => expect(api.to('/api/payments')).toHaveLength(9));
    const keys = new Set(api.to('/api/payments').map((c) => c.idempotencyKey));
    expect(keys.size).toBe(2);
    expect(keys.has([...original][0])).toBe(true);
  });
});

describe('withdrawal dialog', () => {
  it('sends the revisionId captured when it opened, with its own key and generation', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/withdraw'
        ? jsonResponse({ paymentId: 65, status: 'WITHDRAWN', vendorName: 'Pacific Equipment' })
        : undefined;
    const dialog: WithdrawDialog = {
      kind: 'withdraw',
      paymentId: 65,
      revisionId: 63,
      revisionNumber: 1,
      vendorName: 'Pacific Equipment',
      invoiceNumber: 'PE-2024-0142',
      rail: 'WIRE',
      totalCommitment: 50025,
      context: createMutationContext(4),
    };
    const onSuccess = vi.fn();
    renderWithClient(
      <ActionDialog dialog={dialog} onClose={() => undefined} onSuccess={onSuccess} onStale={() => undefined} />,
    );
    expect(screen.getByText(/v1/)).toBeTruthy();
    clickButton('Withdraw request');
    await waitFor(() => expect(onSuccess).toHaveBeenCalledTimes(1));
    const calls = api.to('/api/payments/65/withdraw');
    expect(calls).toHaveLength(1);
    expect(calls[0].body).toEqual({ revisionId: 63, generation: 4 });
    expect(calls[0].idempotencyKey).toBe(dialog.context.operationKey);
    expect(calls[0].perspective).toBe('PREPARER');
  });

  it('surfaces a stale revision as stale without a retry', async () => {
    api.override = (call) =>
      call.path === '/api/payments/65/withdraw'
        ? jsonResponse({ code: 'STALE_REVISION', message: 'changed', details: { currentRevisionId: 99 } }, 409)
        : undefined;
    const onStale = vi.fn();
    renderWithClient(
      <ActionDialog
        dialog={{
          kind: 'withdraw',
          paymentId: 65,
          revisionId: 63,
          revisionNumber: 1,
          vendorName: 'Pacific Equipment',
          invoiceNumber: 'PE-2024-0142',
          rail: 'WIRE',
          totalCommitment: 50025,
          context: createMutationContext(4),
        }}
        onClose={() => undefined}
        onSuccess={() => undefined}
        onStale={onStale}
      />,
    );
    clickButton('Withdraw request');
    await waitFor(() => expect(onStale).toHaveBeenCalledWith('STALE_REVISION'));
    expect(api.to('/api/payments/65/withdraw')).toHaveLength(1);
  });
});
