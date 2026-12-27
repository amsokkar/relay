import { useRef, useState } from 'react';
import { describeError, staleCodeOf } from '@/lib/errors';
import { formatMoney } from '@/lib/format';
import { createMutationContext } from '@/lib/operationKeys';
import { postDeposit, resetDemo, setOutcomeControl } from '@/lib/payments';
import type { StaleCode } from '@/lib/stale';
import { OperationIdentity } from '@/lib/submissionIdentity';
import type { OutcomeMode, PendingResolution } from '@/lib/types';
import type { DemoDialog as DemoDialogState } from '@/lib/uiState';
import { FormFooter } from './FormFooter';
import { Modal } from './Modal';

export const OUTCOME_CHOICES: { mode: OutcomeMode; name: string; description: string }[] = [
  {
    mode: 'NORMAL',
    name: 'Normal processing',
    description: 'The payment completes successfully. This is the default.',
  },
  {
    mode: 'FAILURE',
    name: 'Payment failure',
    description: 'The processor declines the payment. Reserved funds become available again.',
  },
  {
    mode: 'UNCERTAIN_SUCCESS',
    name: 'Lost confirmation · Payment succeeded',
    description: 'Check payment status to confirm that the vendor was paid.',
  },
  {
    mode: 'UNCERTAIN_FAILURE',
    name: 'Lost confirmation · Payment failed',
    description: 'Check payment status to confirm failure and release the funds.',
  },
];

/** Short name for the header note ("Payment failure" or "Lost confirmation"). */
export function scenarioNoteName(mode: OutcomeMode): string {
  return mode === 'FAILURE' ? 'Payment failure' : 'Lost confirmation';
}

interface DemoDialogProps {
  dialog: DemoDialogState;
  /** Deposit already posted per the latest workspace. */
  posted: boolean;
  /** The expected deposit amount from the API. */
  amount: number | undefined;
  /** The API's current setting for the next approval. */
  nextOutcome: OutcomeMode;
  /** Predetermined results of Confirmation-pending payments; shown only here. */
  pendingResolutions: PendingResolution[];
  referenceOf: (paymentId: number) => string;
  onClose: () => void;
  /** The deposit was posted: refresh and notify other tabs. */
  onPosted: () => void;
  /** The next-approval scenario was saved. */
  onApplied: (mode: OutcomeMode) => void;
  /** The demo was reset; carries the new generation. */
  onReset: (generation: number) => void;
  /** The demo was reset elsewhere: the action was not applied. */
  onStale: (code: StaleCode) => void;
}

/**
 * Demo scenarios panel (David only), separate from payment decisions: the
 * incoming deposit, the next payment simulation, and the demo restart. The
 * deposit acts immediately and once; the simulation applies only on "Apply to
 * next approval"; reset needs its own confirmation.
 */
export function DemoDialog({
  dialog,
  posted,
  amount,
  nextOutcome,
  pendingResolutions,
  referenceOf,
  onClose,
  onPosted,
  onApplied,
  onReset,
  onStale,
}: DemoDialogProps) {
  const [justPosted, setJustPosted] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [choice, setChoice] = useState<OutcomeMode>(nextOutcome);
  const [confirmReset, setConfirmReset] = useState(false);
  const inFlight = useRef(false);
  // Each operation owns its identity so one unresolved attempt never lends its key to another.
  const [outcomeIdentity] = useState(() => new OperationIdentity(createMutationContext(dialog.context.generation)));
  const done = posted || justPosted;
  const label = amount === undefined ? 'deposit' : `${formatMoney(amount).replace(/\.00$/, '')} deposit`;

  async function run(action: () => Promise<void>) {
    if (inFlight.current) return;
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await action();
    } catch (failure) {
      if (describeError(failure).kind === 'stale') {
        onStale(staleCodeOf(failure));
        return;
      }
      setError(describeError(failure).message);
    } finally {
      inFlight.current = false;
      setPending(false);
    }
  }

  const deposit = () =>
    run(async () => {
      if (done) return;
      await postDeposit(dialog.context);
      setJustPosted(true);
      onPosted();
    });

  const apply = () =>
    run(async () => {
      await setOutcomeControl(outcomeIdentity.contextFor(`outcome:${choice}`), choice);
      onApplied(choice);
    });

  return (
    <>
      <Modal labelledBy="title" onClose={onClose}>
        <div className="wrap">
          <div className="between">
            <h2 id="title">Demo scenarios</h2>
            <button type="button" aria-label="Close" onClick={onClose}>
              ×
            </button>
          </div>
          <p className="simintro">
            You control the simulated bank here. Try a deposit or choose how the processor responds. No
            real money moves.
          </p>
          <section className="simsection">
            <div className="between">
              <h3>Incoming deposit</h3>
              {done ? (
                <b className="green">✓ {formatMoney(amount ?? 0).replace(/\.00$/, '')} posted</b>
              ) : (
                <button type="button" disabled={pending} onClick={() => void deposit()}>
                  Post {label}
                </button>
              )}
            </div>
            <p>
              {done
                ? 'The deposit is already included in available funds.'
                : 'Add the expected deposit to the available balance now.'}
            </p>
          </section>
          <section className="simsection">
            <h3>Next payment simulation</h3>
            <p>
              Applies to the next approved payment only. After that, normal processing resumes. Only the
              simulator controls these responses.
            </p>
            {OUTCOME_CHOICES.map((option) => (
              <label className="choice" key={option.mode}>
                <input
                  type="radio"
                  name="result"
                  value={option.mode}
                  checked={choice === option.mode}
                  onChange={() => setChoice(option.mode)}
                />
                <span>
                  <b>{option.name}</b>
                  <small>{option.description}</small>
                </span>
              </label>
            ))}
            <small>
              For a lost confirmation, open <b>Exceptions</b>, select the payment and choose{' '}
              <b>Check payment status</b>. This never sends a second payment.
            </small>
            {pendingResolutions.length > 0 && (
              <ul className="simpending">
                {pendingResolutions.map((item) => (
                  <li key={item.paymentId}>
                    {referenceOf(item.paymentId)} · will confirm as{' '}
                    {item.resolution === 'SUCCESS' ? 'Completed' : 'Failed'}
                  </li>
                ))}
              </ul>
            )}
            {error !== null && (
              <div className="field-error" role="alert">
                {error}
              </div>
            )}
            <div className="buttons">
              <button type="button" onClick={onClose}>
                Cancel
              </button>
              <button type="button" className="primary" disabled={pending} onClick={() => void apply()}>
                Apply to next approval
              </button>
            </div>
          </section>
          <div className="simfoot">
            <div>
              <b>Restart demo</b>
              <small>Restore the starting balance and 27 payments.</small>
            </div>
            <button type="button" className="red" onClick={() => setConfirmReset(true)}>
              Reset demo
            </button>
          </div>
        </div>
      </Modal>
      {confirmReset && (
        <ResetConfirm
          generation={dialog.context.generation}
          onCancel={() => setConfirmReset(false)}
          onReset={onReset}
          onStale={onStale}
        />
      )}
    </>
  );
}

/** "Reset demo?" confirmation. Nothing is sent until the user confirms. */
function ResetConfirm({
  generation,
  onCancel,
  onReset,
  onStale,
}: {
  generation: number;
  onCancel: () => void;
  onReset: (generation: number) => void;
  onStale: (code: StaleCode) => void;
}) {
  const [identity] = useState(() => new OperationIdentity(createMutationContext(generation)));
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);

  async function confirm() {
    if (inFlight.current) return;
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const result = await resetDemo(identity.contextFor('reset'));
      onReset(result.generation);
    } catch (failure) {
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
    <Modal labelledBy="reset-title" onClose={onCancel}>
      <div className="wrap">
        <h2 id="reset-title">Reset demo?</h2>
        <p>Restore the original 27 payments and starting balance. All changes in this demo will be lost.</p>
        {error !== null && (
          <div className="field-error" role="alert">
            {error}
          </div>
        )}
        <FormFooter>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button type="button" className="bad" disabled={pending} onClick={() => void confirm()}>
            {pending ? 'Working…' : 'Reset demo'}
          </button>
        </FormFooter>
      </div>
    </Modal>
  );
}
