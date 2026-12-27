import { formatMoney, statusLabel } from './format';
import type { DialogState } from './uiState';
/** An action the server refused because the payment moved on (409). */
export type StaleAction = 'REQUEST_CHANGES' | 'REJECT' | 'RESUBMIT' | 'WITHDRAW' | 'APPROVE' | 'VERIFY';
export type StaleCode = 'STALE_REVISION' | 'INVALID_TRANSITION' | 'STALE_WORKSPACE';
export interface StaleNotice {
  paymentId: number;
  vendorName: string;
  reference: string;
  action: StaleAction;
  code: StaleCode;
}
export const STALE_ACTION_LABELS: Record<StaleAction, string> = {
  REQUEST_CHANGES: 'Request changes',
  REJECT: 'Reject',
  RESUBMIT: 'Resubmit',
  WITHDRAW: 'Withdraw',
  APPROVE: 'Approve',
  VERIFY: 'Check payment status',
};
/** What the refresh learned about the payment (undefined until known). */
export interface CurrentState {
  status: string | undefined;
  /** Still listed under the active tab and filters. */
  visible: boolean;
}
/**
 * Plain-words feedback: names the payment, says the action was NOT applied,
 * and why. Nothing was changed on the server.
 */
export function staleMessage(notice: StaleNotice, current: CurrentState): string {
  const subject = `${notice.vendorName} · ${notice.reference}`;
  const applied = `${STALE_ACTION_LABELS[notice.action]} was not applied.`;
  const now = current.status !== undefined ? statusLabel(current.status) : undefined;
  if (notice.code === 'STALE_WORKSPACE') return `${subject}: ${applied} The demo was reset in another tab.`;
  let why: string;
  if (notice.code === 'INVALID_TRANSITION') {
    why = now !== undefined ? `This request is now ${now}.` : 'This request has already changed.';
  } else {
    why = 'A newer version is available.';
  }
  const where =
    !current.visible && now !== undefined && notice.code === 'STALE_REVISION'
      ? ` It is now ${now}.`
      : !current.visible && notice.code === 'INVALID_TRANSITION'
        ? ' It is no longer in this view.'
        : '';
  return `${subject}: ${applied} ${why}${where}`;
}
/**
 * After a refused action and refresh: keep the selection on that payment when
 * it is still listed; otherwise release it so the list position is kept and
 * the notice says where the payment went.
 */
export function decideSelection(
  selectedId: number | null,
  noticePaymentId: number,
  visibleIds: readonly number[],
): 'keep' | 'release' {
  if (selectedId !== noticePaymentId) return 'keep';
  return visibleIds.includes(noticePaymentId) ? 'keep' : 'release';
}
/** Build the notice for a refused action from the dialog that attempted it. */
export function noticeFromDialog(
  dialog: DialogState | null,
  code: StaleCode,
  referenceOf: (paymentId: number) => string | undefined,
): StaleNotice | null {
  if (dialog === null || dialog.kind === 'guide' || dialog.kind === 'demo') return null;
  if (dialog.kind === 'form') {
    if (dialog.payment === null || dialog.paymentId === null) return null;
    return {
      paymentId: dialog.paymentId,
      vendorName: dialog.payment.vendorName,
      reference: dialog.payment.reference,
      action: 'RESUBMIT',
      code,
    };
  }
  return {
    paymentId: dialog.paymentId,
    vendorName: dialog.vendorName,
    reference: referenceOf(dialog.paymentId) ?? `RLY-${dialog.paymentId}`,
    action:
      dialog.kind === 'withdraw'
        ? 'WITHDRAW'
        : dialog.kind === 'approve'
          ? 'APPROVE'
          : dialog.kind === 'verify'
            ? 'VERIFY'
            : dialog.action,
    code,
  };
}

/** David's decline: names the payment, says it was not approved and remains pending. */
export function declineMessage(vendorName: string, shortfall: string | number): string {
  return `${vendorName} was not approved. Additional funds needed ${formatMoney(shortfall)}. It remains pending approval.`;
}
