import { useRef, useState, type FormEvent } from 'react';
import { describeError, staleCodeOf } from '@/lib/errors';
import type { StaleCode } from '@/lib/stale';
import { formatMoney, railLabel } from '@/lib/format';
import { reviewPayment, verifyPayment, withdrawPayment } from '@/lib/payments';
import { OperationIdentity } from '@/lib/submissionIdentity';
import type { PaymentResult } from '@/lib/types';
import type { ReviewDialog, VerifyDialog, WithdrawDialog } from '@/lib/uiState';
import { FormFooter } from './FormFooter';
import { Modal } from './Modal';

interface ActionDialogProps {
  dialog: ReviewDialog | WithdrawDialog | VerifyDialog;
  onClose: () => void;
  onSuccess: (payment: PaymentResult) => void;
  /** The payment moved on (STALE_REVISION / INVALID_TRANSITION): refresh, no mutation. */
  onStale: (code: StaleCode) => void;
}

/**
 * Request changes, Reject, and Withdraw confirmations. The dialog is bound to
 * the revision and operation context captured when it opened (Requirement
 * 3.15): it reads only from `dialog`, never from live workspace data.
 */
export function ActionDialog({ dialog, onClose, onSuccess, onStale }: ActionDialogProps) {
  const isReview = dialog.kind === 'review';
  const [identity] = useState(() => new OperationIdentity(dialog.context));
  const [reason, setReason] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState(false);
  const area = useRef<HTMLTextAreaElement>(null);
  const inFlight = useRef(false);

  const reject = dialog.kind === 'review' && dialog.action === 'REJECT';
  const title =
    dialog.kind === 'withdraw'
      ? 'Withdraw request?'
      : dialog.kind === 'verify'
        ? 'Check payment status?'
        : dialog.action === 'REJECT'
          ? 'Reject?'
          : 'Request changes?';
  const submitLabel =
    dialog.kind === 'withdraw'
      ? 'Withdraw request'
      : dialog.kind === 'verify'
        ? 'Check payment status'
        : reject
          ? 'Reject'
          : 'Request changes';
  const placeholder = reject ? 'Why should this payment be rejected?' : 'What should Sarah correct?';

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (inFlight.current) return;
    if (dialog.kind === 'review' && reason.trim() === '') {
      setError('Enter a reason for Sarah.');
      area.current?.focus();
      return;
    }
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const signature = `${dialog.kind}:${dialog.revisionId}:${reason.trim()}`;
      const context = identity.contextFor(signature);
      const payment =
        dialog.kind === 'review'
          ? await reviewPayment(context, dialog, reason)
          : dialog.kind === 'verify'
            ? await verifyPayment(context, dialog)
            : await withdrawPayment(context, dialog);
      onSuccess(payment);
    } catch (failure) {
      const outcome = describeError(failure);
      if (outcome.kind === 'stale') {
        onStale(staleCodeOf(failure));
        return;
      }
      setError(
        outcome.kind === 'validation'
          ? (outcome.fieldErrors.reason ?? outcome.message)
          : outcome.message,
      );
    } finally {
      inFlight.current = false;
      setPending(false);
    }
  }

  return (
    <Modal labelledBy="title" onClose={onClose}>
      <form className="wrap" onSubmit={submit} noValidate>
        <h2 id="title">{title}</h2>
        <h3 style={{ marginTop: 12 }}>{dialog.vendorName}</h3>
        <small>
          {dialog.invoiceNumber} · {railLabel(dialog.rail)} · v{dialog.revisionNumber}
        </small>
        <div className="between line">
          <span className="muted">Total debit</span>
          <b>{formatMoney(dialog.totalCommitment)}</b>
        </div>
        {isReview && (
          <label>
            Reason for Sarah
            <textarea
              ref={area}
              name="reason"
              rows={3}
              maxLength={500}
              required
              value={reason}
              placeholder={placeholder}
              aria-invalid={error !== null}
              aria-describedby={error !== null ? 'action-error' : undefined}
              onChange={(e) => setReason(e.target.value)}
            />
          </label>
        )}
        <p>
          {dialog.kind === 'withdraw'
            ? 'Withdrawal is permanent. This request cannot be resubmitted.'
            : dialog.kind === 'verify'
              ? 'Retrieve the original payment result without sending another payment.'
              : reject
              ? 'Rejection is final. A new request would be required.'
              : 'Sarah can edit and resubmit this request.'}
        </p>
        {error !== null && (
          <div className="field-error" id="action-error" role="alert">
            {error}
          </div>
        )}
        <FormFooter>
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            className={reject || dialog.kind === 'withdraw' ? 'bad' : 'primary'}
            disabled={pending}
          >
            {pending ? 'Working…' : submitLabel}
          </button>
        </FormFooter>
      </form>
    </Modal>
  );
}
