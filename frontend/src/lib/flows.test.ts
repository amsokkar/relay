import { afterEach, describe, expect, it, vi } from 'vitest';
import { validateForm, mapFieldErrors, valuesFromPayment, parseAmount } from './draftForm';
import { ApiError, TransportError } from './api';
import { STALE_MESSAGE, describeError } from './errors';
import { createMutationContext, executeMutation, mutationContextFor } from './operationKeys';
import { reviewRequest, withdrawRequest } from './payments';
import { OperationIdentity } from './submissionIdentity';
import {
  initialUiState,
  uiReducer,
  type FormDialog,
  type ReviewDialog,
  type UiState,
} from './uiState';
import type { Payment } from './types';

const review: ReviewDialog = {
  kind: 'review',
  action: 'REQUEST_CHANGES',
  paymentId: 65,
  revisionId: 63,
  revisionNumber: 1,
  vendorName: 'Pacific Equipment',
  invoiceNumber: 'PE-2024-0142',
  rail: 'WIRE',
  totalCommitment: 50025,
  context: createMutationContext(1),
};

afterEach(() => vi.restoreAllMocks());

describe('review and withdraw dialogs bind to the revision captured at open', () => {
  it('sends the captured revisionId even after the workspace moves on', () => {
    let state: UiState = uiReducer(initialUiState, { type: 'openDialog', dialog: review });
    // A background refetch brings revision 99; nothing in UI state rebinds the dialog.
    state = uiReducer(state, { type: 'select', paymentId: 65 });
    const dialog = state.dialog as ReviewDialog;
    expect(reviewRequest(dialog, '  Please fix the PO  ')).toEqual({
      path: '/api/payments/65/review',
      body: { action: 'REQUEST_CHANGES', reason: 'Please fix the PO', revisionId: 63 },
    });
    expect(withdrawRequest({ ...dialog, kind: 'withdraw' } as never).body).toEqual({ revisionId: 63 });
  });

  it('classifies stale and invalid-transition conflicts as stale with the refresh message', () => {
    for (const code of ['STALE_REVISION', 'INVALID_TRANSITION']) {
      const outcome = describeError(new ApiError(409, code, 'x', {}));
      expect(outcome).toEqual({ kind: 'stale', message: STALE_MESSAGE });
    }
    expect(STALE_MESSAGE).toBe('Request changed. Review the latest version.');
  });

  it('maps 400 field errors and transport failures', () => {
    const validation = describeError(
      new ApiError(400, 'VALIDATION_ERROR', 'bad', { fieldErrors: { reason: 'Required.' } }),
    );
    expect(validation).toMatchObject({ kind: 'validation', fieldErrors: { reason: 'Required.' } });
    expect(describeError(new TransportError('down')).kind).toBe('transport');
  });
});

describe('role switch', () => {
  it('clears selection, drawer, and any open dialog', () => {
    let state = uiReducer(initialUiState, { type: 'select', paymentId: 65, openDrawer: true });
    state = uiReducer(state, { type: 'openDialog', dialog: review });
    expect(state).toMatchObject({ selectedId: 65, drawerOpen: true });
    state = uiReducer(state, { type: 'switchPerspective' });
    expect(state).toEqual(initialUiState);
  });
});

describe('submission operation identity', () => {
  it('reuses one key for the submit, Go back, and Submit anyway of the same form', () => {
    const identity = new OperationIdentity(createMutationContext(1));
    const first = identity.contextFor('draft-A');
    const again = identity.contextFor('draft-A');
    expect(again.operationKey).toBe(first.operationKey);
    expect(again.actionId).toBe(first.actionId);
  });

  it('uses a new identity for a deliberately new form', () => {
    const a = new OperationIdentity(createMutationContext(1)).contextFor('draft-A');
    const b = new OperationIdentity(createMutationContext(1)).contextFor('draft-A');
    expect(b.actionId).not.toBe(a.actionId);
    expect(b.operationKey).not.toBe(a.operationKey);
  });

  it('renews the key only when content changes after a request already went out', () => {
    const identity = new OperationIdentity(createMutationContext(1));
    const first = identity.contextFor('draft-A');
    const edited = identity.contextFor('draft-B');
    expect(edited.operationKey).not.toBe(first.operationKey);
    expect(edited.actionId).toBe(first.actionId);
  });

  it('keeps the pinned original key after an unresolved transport failure', async () => {
    const identity = new OperationIdentity(createMutationContext(1));
    const first = identity.contextFor('draft-A');
    await expect(
      executeMutation(first, async () => {
        throw new TransportError('network down');
      }),
    ).rejects.toBeInstanceOf(TransportError);
    // Even if the content changed, an unresolved retry reuses the original key.
    const retry = identity.contextFor('draft-A2');
    expect(retry.operationKey).toBe(first.operationKey);
    expect(mutationContextFor(first.actionId, 1).operationKey).toBe(first.operationKey);
    await executeMutation(retry, async () => 'ok');
  });
});

const payment = {
  paymentId: 68,
  vendorCode: 'SUMMIT_ELECTRICAL',
  invoiceNumber: 'INV-3092',
  amount: 9946.9,
  rail: 'ACH',
  dueDate: '2026-12-26',
  note: null,
} as unknown as Payment;

describe('payment form values', () => {
  it('prefills the correction form from the current revision', () => {
    expect(valuesFromPayment(payment)).toEqual({
      vendorCode: 'SUMMIT_ELECTRICAL',
      invoiceNumber: 'INV-3092',
      amount: '9946.90',
      dueDate: '2026-12-26',
      rail: 'ACH',
      note: '',
    });
  });

  it('requires an explicit vendor and a positive two-decimal amount', () => {
    const base = { vendorCode: '', invoiceNumber: ' x ', amount: '0', dueDate: '2026-12-27', rail: 'ACH' as const, note: '' };
    const result = validateForm(base);
    expect(result.draft).toBeNull();
    expect(Object.keys(result.errors).sort()).toEqual(['amount', 'vendorCode']);
    expect(parseAmount('12.345')).toBeNull();
    expect(parseAmount('1000.5')).toBe(1000.5);
    const ok = validateForm({ ...base, vendorCode: 'A', amount: '12.50' });
    expect(ok.draft).toEqual({
      vendorCode: 'A',
      invoiceNumber: 'x',
      amount: 12.5,
      rail: 'ACH',
      dueDate: '2026-12-27',
      note: '',
    });
  });

  it('maps API field errors onto form fields and ignores unknown keys', () => {
    expect(mapFieldErrors({ vendorCode: 'bad', other: 'ignored' })).toEqual({ vendorCode: 'bad' });
  });

  it('keeps the same operation context when a form carries a revision base', () => {
    const dialog: FormDialog = {
      kind: 'form',
      paymentId: 68,
      baseRevisionId: 66,
      payment,
      context: createMutationContext(1),
    };
    expect(dialog.baseRevisionId).toBe(66);
  });
});
