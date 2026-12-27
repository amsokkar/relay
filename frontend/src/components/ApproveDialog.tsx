import { useRef, useState, type FormEvent } from 'react';
import { describeError, insufficientFundsShortfall, staleCodeOf } from '@/lib/errors';
import { formatMoney, railLabel } from '@/lib/format';
import { approvePayment } from '@/lib/payments';
import type { StaleCode } from '@/lib/stale';
import { OperationIdentity } from '@/lib/submissionIdentity';
import type { PaymentResult } from '@/lib/types';
import type { ApproveDialog as ApproveDialogState } from '@/lib/uiState';
import { FormFooter } from './FormFooter';
import { Modal } from './Modal';

export const FINALITY_COPY =
  'Approving reserves the funds and begins simulated processing. Approved payments cannot be withdrawn or canceled.';

interface ApproveDialogProps {
  dialog: ApproveDialogState;
  onClose: () => void;
  onSuccess: (payment: PaymentResult) => void;
  /** 409 INSUFFICIENT_FUNDS: not approved; the payment stays pending. */
  onDeclined: (shortfall: string) => void;
  /** The payment moved on: refresh, no mutation. */
  onStale: (code: StaleCode) => void;
}

/**
 * "Approve & send?" confirmation. Bound to the revision, figures, and operation
 * context captured when it opened (Requirements 3.15, 5.4): it reads only from
 * `dialog`, never from live workspace data, so a refetch cannot rebind it.
 */
export function ApproveDialog({ dialog, onClose, onSuccess, onDeclined, onStale }: ApproveDialogProps) {
  const [identity] = useState(() => new OperationIdentity(dialog.context));
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState(false);
  const inFlight = useRef(false);

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (inFlight.current) return;
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const context = identity.contextFor(`approve:${dialog.revisionId}`);
      onSuccess(await approvePayment(context, dialog));
    } catch (failure) {
      const shortfall = insufficientFundsShortfall(failure);
      if (shortfall !== null) {
        onDeclined(shortfall);
        return;
      }
      const outcome = describeError(failure);
      if (outcome.kind === 'stale') {
        onStale(staleCodeOf(failure));
        return;
      }
      setError(outcome.message);
    } finally {
      inFlight.current = false;
      setPending(false);
    }
  }

  return (
    <Modal labelledBy="title" onClose={onClose}>
      <form className="wrap" onSubmit={submit} noValidate>
        <h2 id="title">Approve &amp; send?</h2>
        <h3 style={{ marginTop: 12 }}>{dialog.vendorName}</h3>
        <small>
          {dialog.invoiceNumber} · {railLabel(dialog.rail)} · v{dialog.revisionNumber}
        </small>
        <div className="between line">
          <span className="muted">Payment amount</span>
          <b>{formatMoney(dialog.amount)}</b>
        </div>
        <div className="between line">
          <span className="muted">{railLabel(dialog.rail)} fee</span>
          <b>{formatMoney(dialog.fee)}</b>
        </div>
        <div className="between line">
          <span className="muted">Total debit</span>
          <b>{formatMoney(dialog.totalCommitment)}</b>
        </div>
        <div className="between line">
          <span className="muted">Available after approval</span>
          <b>{formatMoney(dialog.projectedAvailableBalance)}</b>
        </div>
        <p>{FINALITY_COPY}</p>
        {error !== null && (
          <div className="field-error" id="action-error" role="alert">
            {error}
          </div>
        )}
        <FormFooter>
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={pending}>
            {pending ? 'Working…' : 'Approve & send'}
          </button>
        </FormFooter>
      </form>
    </Modal>
  );
}
