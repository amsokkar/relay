import type { MutationContext } from './operationKeys';
import type { Payment, Rail } from './types';

/**
 * Local UI state: the selected payment, drawer, and the single open dialog.
 * Review and withdraw dialogs capture the revision (and operation context)
 * displayed when they opened and never rebind (Requirement 3.15). Switching
 * perspective clears everything role-specific (Requirement 4.8).
 */
export interface ReviewDialog {
  kind: 'review';
  action: 'REQUEST_CHANGES' | 'REJECT';
  paymentId: number;
  revisionId: number;
  revisionNumber: number;
  vendorName: string;
  invoiceNumber: string;
  rail: Rail;
  totalCommitment: number;
  context: MutationContext;
}

/** Approve & send confirmation: everything shown is captured when it opened. */
export interface ApproveDialog {
  kind: 'approve';
  paymentId: number;
  revisionId: number;
  revisionNumber: number;
  vendorName: string;
  invoiceNumber: string;
  rail: Rail;
  amount: number;
  fee: number;
  totalCommitment: number;
  projectedAvailableBalance: number;
  context: MutationContext;
}
/** Check payment status for a Confirmation-pending payment (David only). */
export interface VerifyDialog {
  kind: 'verify';
  paymentId: number;
  revisionId: number;
  revisionNumber: number;
  vendorName: string;
  invoiceNumber: string;
  rail: Rail;
  totalCommitment: number;
  context: MutationContext;
}
export interface DemoDialog {
  kind: 'demo';
  context: MutationContext;
}
export interface WithdrawDialog {
  kind: 'withdraw';
  paymentId: number;
  revisionId: number;
  revisionNumber: number;
  vendorName: string;
  invoiceNumber: string;
  rail: Rail;
  totalCommitment: number;
  context: MutationContext;
}

export interface FormDialog {
  kind: 'form';
  /** Present when correcting an existing payment. */
  paymentId: number | null;
  /** Revision the correction is based on (baseRevisionId). */
  baseRevisionId: number | null;
  /** Snapshot of the payment being corrected, captured when the form opened. */
  payment: Payment | null;
  context: MutationContext;
}

export interface GuideDialog {
  kind: 'guide';
}

export type DialogState =
  | ReviewDialog
  | WithdrawDialog
  | ApproveDialog
  | VerifyDialog
  | DemoDialog
  | FormDialog
  | GuideDialog;

export interface UiState {
  selectedId: number | null;
  drawerOpen: boolean;
  dialog: DialogState | null;
}

export const initialUiState: UiState = { selectedId: null, drawerOpen: false, dialog: null };

export type UiAction =
  | { type: 'select'; paymentId: number | null; openDrawer?: boolean }
  | { type: 'closeDrawer' }
  | { type: 'openDialog'; dialog: DialogState }
  | { type: 'closeDialog' }
  | { type: 'switchPerspective' };

export function uiReducer(state: UiState, action: UiAction): UiState {
  switch (action.type) {
    case 'select':
      return {
        ...state,
        selectedId: action.paymentId,
        drawerOpen: action.openDrawer === true && action.paymentId !== null,
      };
    case 'closeDrawer':
      return { ...state, drawerOpen: false };
    case 'openDialog':
      return { ...state, dialog: action.dialog };
    case 'closeDialog':
      return { ...state, dialog: null };
    case 'switchPerspective':
      return initialUiState;
    default:
      return state;
  }
}
