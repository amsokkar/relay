import { apiFetch, apiGet, apiMutate } from './api';
import type { MutationContext } from './operationKeys';
import { apiQueryString, type ApiFilters } from './viewState';
import type {
  DuplicateWarning,
  OutcomeMode,
  PaymentDraft,
  PaymentResult,
  PaymentStatus,
  Vendor,
  Workspace,
} from './types';
import type { ApproveDialog, ReviewDialog, VerifyDialog, WithdrawDialog } from './uiState';

export function fetchWorkspace(filters: ApiFilters): Promise<Workspace> {
  const query = apiQueryString(filters);
  return apiGet<Workspace>(query === '' ? '/api/workspace' : `/api/workspace?${query}`);
}

export function fetchVendors(): Promise<Vendor[]> {
  return apiGet<Vendor[]>('/api/vendors');
}

export async function checkDuplicates(
  draft: PaymentDraft,
  excludePaymentId?: number,
): Promise<DuplicateWarning[]> {
  const response = await apiFetch('/api/payments/duplicate-check', {
    method: 'POST',
    body: JSON.stringify(excludePaymentId === undefined ? draft : { ...draft, excludePaymentId }),
  });
  const body = (await response.json()) as { warnings?: DuplicateWarning[] };
  return body.warnings ?? [];
}

export function submitPayment(
  context: MutationContext,
  draft: PaymentDraft,
): Promise<PaymentResult> {
  return apiMutate<PaymentResult>(context, '/api/payments', { body: JSON.stringify(draft) });
}

export function resubmitPayment(
  context: MutationContext,
  paymentId: number,
  baseRevisionId: number,
  draft: PaymentDraft,
): Promise<PaymentResult> {
  return apiMutate<PaymentResult>(context, `/api/payments/${paymentId}/revisions`, {
    body: JSON.stringify({ ...draft, baseRevisionId }),
  });
}

/** Request for a review, bound to the revision captured when the dialog opened. */
export function reviewRequest(dialog: ReviewDialog, reason: string) {
  return {
    path: `/api/payments/${dialog.paymentId}/review`,
    body: { action: dialog.action, reason: reason.trim(), revisionId: dialog.revisionId },
  };
}

export function withdrawRequest(dialog: WithdrawDialog) {
  return {
    path: `/api/payments/${dialog.paymentId}/withdraw`,
    body: { revisionId: dialog.revisionId },
  };
}

export function reviewPayment(
  context: MutationContext,
  dialog: ReviewDialog,
  reason: string,
): Promise<PaymentResult> {
  const request = reviewRequest(dialog, reason);
  return apiMutate<PaymentResult>(context, request.path, { body: JSON.stringify(request.body) });
}

export function withdrawPayment(
  context: MutationContext,
  dialog: WithdrawDialog,
): Promise<PaymentResult> {
  const request = withdrawRequest(dialog);
  return apiMutate<PaymentResult>(context, request.path, { body: JSON.stringify(request.body) });
}

/** Approval pinned to the revision captured when the confirmation opened. */
export function approvePayment(context: MutationContext, dialog: ApproveDialog): Promise<PaymentResult> {
  return apiMutate<PaymentResult>(context, `/api/payments/${dialog.paymentId}/review`, {
    body: JSON.stringify({ action: 'APPROVE', revisionId: dialog.revisionId }),
  });
}

export interface DepositResult {
  posted: boolean;
  outcomeCode: 'DEPOSIT_POSTED' | 'DEPOSIT_ALREADY_POSTED';
}

export function postDeposit(context: MutationContext): Promise<DepositResult> {
  return apiMutate<DepositResult>(context, '/api/demo/deposit');
}

/** Retrieve the original result of a Confirmation-pending payment (never sends another payment). */
export function verifyPayment(context: MutationContext, dialog: VerifyDialog): Promise<PaymentResult> {
  return apiMutate<PaymentResult>(context, `/api/payments/${dialog.paymentId}/verify`);
}

export function setOutcomeControl(
  context: MutationContext,
  mode: OutcomeMode,
): Promise<{ nextOutcome: OutcomeMode }> {
  return apiMutate<{ nextOutcome: OutcomeMode }>(context, '/api/demo/outcome-control', {
    body: JSON.stringify({ mode }),
  });
}

export function resetDemo(context: MutationContext): Promise<{ generation: number }> {
  return apiMutate<{ generation: number }>(context, '/api/demo/reset');
}

const SETTLED_TOAST: Partial<Record<PaymentStatus, string>> = {
  COMPLETED: 'Completed',
  FAILED: 'Failed',
  UNCERTAIN: 'Confirmation pending · See Exceptions',
};

/** Payments that left PROCESSING between two fetches (status undefined when no longer listed). */
export function processingTransitions(
  previous: ReadonlyMap<number, { status: PaymentStatus; vendorName: string }>,
  next: ReadonlyMap<number, PaymentStatus>,
): { paymentId: number; vendorName: string; status: PaymentStatus | undefined }[] {
  const out: { paymentId: number; vendorName: string; status: PaymentStatus | undefined }[] = [];
  for (const [paymentId, before] of previous) {
    const now = next.get(paymentId);
    if (before.status === 'PROCESSING' && now !== 'PROCESSING') {
      out.push({ paymentId, vendorName: before.vendorName, status: now });
    }
  }
  return out;
}

export function transitionMessage(vendorName: string, status: PaymentStatus): string | null {
  const text = SETTLED_TOAST[status];
  return text === undefined ? null : `${vendorName} · ${text}`;
}
