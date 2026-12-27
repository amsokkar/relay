import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import {
  emptyFormValues,
  mapFieldErrors,
  parseAmount,
  validateForm,
  valuesFromPayment,
  type FormErrors,
  type FormValues,
} from '@/lib/draftForm';
import { describeError, friendlyMessage, staleCodeOf } from '@/lib/errors';
import type { StaleCode } from '@/lib/stale';
import { deliveryEstimate, estimatedTotal, scheduledFee } from '@/lib/feeSchedule';
import {
  addDays,
  daysUntil,
  formatDate,
  formatMoney,
  railLabel,
  statusLabel,
} from '@/lib/format';
import {
  checkDuplicates,
  fetchVendors,
  fetchWorkspace,
  resubmitPayment,
  submitPayment,
} from '@/lib/payments';
import { workspaceQueryKey } from '@/lib/queryClient';
import { OperationIdentity } from '@/lib/submissionIdentity';
import type {
  DuplicateWarning,
  Payment,
  PaymentDraft,
  PaymentResult,
  Rail,
} from '@/lib/types';
import type { FormDialog } from '@/lib/uiState';
import { FormFooter } from './FormFooter';
import { Modal } from './Modal';
import { PaymentHistory, ReviewComment, StatusBadge } from './PaymentDetail';

interface PaymentFormProps {
  dialog: FormDialog;
  businessDate: string;
  zone: string;
  onClose: () => void;
  onSuccess: (result: PaymentResult) => void;
  onStale: (code: StaleCode) => void;
}

interface DuplicateMatch {
  warning: DuplicateWarning;
  existing: Payment | undefined;
}

const FIELD_ORDER: (keyof FormErrors)[] = ['vendorCode', 'invoiceNumber', 'amount', 'dueDate', 'rail', 'note'];
const FIELD_NAME: Record<keyof FormErrors, string> = {
  vendorCode: 'vendor',
  invoiceNumber: 'invoice',
  amount: 'amount',
  dueDate: 'due',
  rail: 'rail',
  note: 'note',
};

/**
 * New payment / Edit & resubmit flow (form → optional duplicate preflight →
 * submit). Values live in this component's state, so inspecting a match and
 * choosing Go back never loses input (Requirement 1.13). One
 * `OperationIdentity` covers the whole flow: Submit anyway and unresolved
 * retries reuse the same key; a newly opened form builds a new identity.
 */
export function PaymentForm({
  dialog,
  businessDate,
  zone,
  onClose,
  onSuccess,
  onStale,
}: PaymentFormProps) {
  const payment = dialog.payment ?? undefined;
  const editing = dialog.paymentId !== null && payment !== undefined;
  const queryClient = useQueryClient();
  const vendors = useQuery({ queryKey: ['vendors'], queryFn: fetchVendors, staleTime: 5 * 60_000 });
  const [identity] = useState(() => new OperationIdentity(dialog.context));
  const [values, setValues] = useState<FormValues>(() =>
    payment !== undefined && dialog.paymentId !== null
      ? valuesFromPayment(payment)
      : emptyFormValues(addDays(businessDate, 1)),
  );
  const [errors, setErrors] = useState<FormErrors>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [stage, setStage] = useState<'form' | 'duplicate'>('form');
  const [matches, setMatches] = useState<DuplicateMatch[]>([]);
  const [draft, setDraft] = useState<PaymentDraft | null>(null);
  const [pending, setPending] = useState(false);
  const inFlight = useRef(false);
  const formRef = useRef<HTMLFormElement>(null);

  const amount = parseAmount(values.amount);
  const dueDays = values.dueDate === '' ? null : daysUntil(values.dueDate, businessDate);
  const vendorName = vendors.data?.find((v) => v.vendorCode === values.vendorCode)?.vendorName ?? '';

  function set<K extends keyof FormValues>(key: K, value: FormValues[K]) {
    setValues((current) => ({ ...current, [key]: value }));
    if (key in errors) setErrors((current) => ({ ...current, [key]: undefined }));
  }

  function focusFirst(found: FormErrors) {
    const first = FIELD_ORDER.find((key) => found[key] !== undefined);
    if (first === undefined) return;
    const el = formRef.current?.elements.namedItem(FIELD_NAME[first]);
    if (el instanceof HTMLElement) el.focus();
  }

  async function transmit(toSend: PaymentDraft) {
    const base = dialog.baseRevisionId;
    const signature = JSON.stringify({ toSend, base });
    const context = identity.contextFor(signature);
    return dialog.paymentId !== null && base !== null
      ? resubmitPayment(context, dialog.paymentId, base, toSend)
      : submitPayment(context, toSend);
  }

  async function finish(toSend: PaymentDraft) {
    try {
      const result = await transmit(toSend);
      onSuccess(result);
    } catch (failure) {
      const outcome = describeError(failure);
      if (outcome.kind === 'stale') {
        onStale(staleCodeOf(failure));
        return;
      }
      if (outcome.kind === 'validation') {
        const mapped = mapFieldErrors(outcome.fieldErrors);
        setStage('form');
        setErrors(mapped);
        setFormError(Object.keys(mapped).length > 0 ? null : outcome.message);
        window.setTimeout(() => focusFirst(mapped), 0);
        return;
      }
      setFormError(outcome.message);
    }
  }

  async function onSubmit(event: FormEvent) {
    event.preventDefault();
    if (inFlight.current) return;
    if (stage === 'duplicate') {
      if (draft === null) return;
      inFlight.current = true;
      setPending(true);
      setFormError(null);
      try {
        await finish(draft);
      } finally {
        inFlight.current = false;
        setPending(false);
      }
      return;
    }
    const checked = validateForm(values);
    setErrors(checked.errors);
    if (checked.draft === null) {
      setFormError(null);
      focusFirst(checked.errors);
      return;
    }
    const toSend = checked.draft;
    inFlight.current = true;
    setPending(true);
    setFormError(null);
    try {
      let warnings: DuplicateWarning[];
      try {
        warnings = await checkDuplicates(toSend, dialog.paymentId ?? undefined);
      } catch (failure) {
        const outcome = describeError(failure);
        if (outcome.kind === 'validation') {
          const mapped = mapFieldErrors(outcome.fieldErrors);
          setErrors(mapped);
          setFormError(Object.keys(mapped).length > 0 ? null : outcome.message);
          window.setTimeout(() => focusFirst(mapped), 0);
        } else {
          setFormError(outcome.message);
        }
        return;
      }
      if (warnings.length === 0) {
        await finish(toSend);
        return;
      }
      let known: Payment[] = [];
      try {
        const workspace = await queryClient.fetchQuery({
          queryKey: workspaceQueryKey('PREPARER', {}),
          queryFn: () => fetchWorkspace({}),
          staleTime: 5_000,
        });
        known = workspace.payments;
      } catch {
        known = [];
      }
      setDraft(toSend);
      setMatches(
        warnings.map((warning) => ({
          warning,
          existing: known.find((p) => p.paymentId === warning.paymentId),
        })),
      );
      setStage('duplicate');
    } finally {
      inFlight.current = false;
      setPending(false);
    }
  }

  function goBack() {
    setStage('form');
    setFormError(null);
  }

  const closeOrBack = stage === 'duplicate' ? goBack : onClose;
  const rail: Rail = values.rail;

  if (stage === 'duplicate' && draft !== null) {
    return (
      <Modal labelledBy="title" onClose={closeOrBack}>
        <form className="wrap" onSubmit={onSubmit} noValidate>
          <h2 id="title">Possible duplicate payment</h2>
          <p>
            {vendorName || 'This vendor'} already has a request for invoice{' '}
            <b>{draft.invoiceNumber}</b>. Continue only if this is intentional.
          </p>
          {matches.map(({ warning, existing }) => (
            <div className="comment" key={warning.paymentId}>
              <b>{existing?.reference ?? `RLY-${warning.paymentId}`}</b>{' '}
              <StatusBadge status={warning.status} />
              {existing !== undefined && (
                <div className="between line">
                  <span className="muted">{railLabel(existing.rail)}</span>
                  <b>{formatMoney(existing.amount)}</b>
                </div>
              )}
              <details>
                <summary>View existing payment</summary>
                <p>
                  {[
                    warning.vendorName,
                    warning.invoiceNumber,
                    statusLabel(warning.status),
                    existing !== undefined ? `Due ${formatDate(existing.dueDate, true)}` : null,
                  ]
                    .filter(Boolean)
                    .join(' · ')}
                </p>
                {existing !== undefined && <PaymentHistory payment={existing} zone={zone} open />}
              </details>
            </div>
          ))}
          {formError !== null && (
            <div className="field-error" role="alert">
              {formError}
            </div>
          )}
          <FormFooter>
            <button type="button" onClick={goBack}>
              Go back
            </button>
            <button type="submit" className="primary" disabled={pending}>
              {pending ? 'Submitting…' : 'Submit anyway'}
            </button>
          </FormFooter>
        </form>
      </Modal>
    );
  }

  return (
    <Modal labelledBy="title" onClose={closeOrBack}>
      <form className="wrap" onSubmit={onSubmit} noValidate ref={formRef}>
        <h2 id="title">{editing ? 'Edit & resubmit payment' : 'New payment'}</h2>
        {editing && payment !== undefined && (
          <>
            <ReviewComment payment={payment} />
            <small>
              {payment.reference} · Version {payment.revisionNumber} → Version{' '}
              {payment.revisionNumber + 1}
            </small>
          </>
        )}
        <label>
          Approved vendor
          <select
            name="vendor"
            required
            value={values.vendorCode}
            aria-invalid={errors.vendorCode !== undefined}
            onChange={(e) => set('vendorCode', e.target.value)}
          >
            <option value="">Select a vendor</option>
            {vendors.data?.map((v) => (
              <option key={v.vendorCode} value={v.vendorCode}>
                {v.vendorName}
              </option>
            ))}
          </select>
          {errors.vendorCode !== undefined && <span className="field-error" role="alert">{errors.vendorCode}</span>}
          {vendors.isError && <span className="field-error" role="alert">{friendlyMessage(vendors.error)} Close and reopen the form.</span>}
        </label>
        <label>
          Invoice reference
          <input
            name="invoice"
            required
            maxLength={64}
            value={values.invoiceNumber}
            aria-invalid={errors.invoiceNumber !== undefined}
            onChange={(e) => set('invoiceNumber', e.target.value)}
          />
          {errors.invoiceNumber !== undefined && <span className="field-error" role="alert">{errors.invoiceNumber}</span>}
        </label>
        <label>
          Amount (USD)
          <input
            name="amount"
            required
            type="number"
            step="0.01"
            min="0.01"
            max="999999999999.99"
            inputMode="decimal"
            value={values.amount}
            aria-invalid={errors.amount !== undefined}
            onChange={(e) => set('amount', e.target.value)}
          />
          {errors.amount !== undefined && <span className="field-error" role="alert">{errors.amount}</span>}
        </label>
        <label>
          Invoice due date
          <input
            name="due"
            type="date"
            required
            value={values.dueDate}
            aria-invalid={errors.dueDate !== undefined}
            onChange={(e) => set('dueDate', e.target.value)}
          />
          {errors.dueDate !== undefined && <span className="field-error" role="alert">{errors.dueDate}</span>}
        </label>
        <div className="flex">
          {[
            ['Today', 0],
            ['Tomorrow', 1],
            ['In 7 days', 7],
          ].map(([label, days]) => (
            <button
              type="button"
              key={label}
              onClick={() => set('dueDate', addDays(businessDate, Number(days)))}
            >
              {label}
            </button>
          ))}
        </div>
        <label>
          Payment method
          <select
            name="rail"
            value={values.rail}
            onChange={(e) => set('rail', e.target.value as Rail)}
          >
            <option value="ACH">ACH</option>
            <option value="WIRE">Wire</option>
          </select>
        </label>
        <small>
          {deliveryEstimate(rail)} · Simulated estimate after approval.
          {dueDays !== null && dueDays < 0
            ? ' Invoice overdue.'
            : dueDays !== null && rail === 'ACH' && dueDays < 3
              ? ' May arrive late. Consider a wire.'
              : ''}
        </small>
        <label>
          Note (optional)
          <input
            name="note"
            maxLength={250}
            value={values.note}
            aria-invalid={errors.note !== undefined}
            onChange={(e) => set('note', e.target.value)}
          />
          {errors.note !== undefined && <span className="field-error" role="alert">{errors.note}</span>}
        </label>
        <div className="comment cost" aria-live="polite">
          {amount !== null && (
            <div className="between line">
              <span className="muted">Payment amount</span>
              <b>{formatMoney(amount)}</b>
            </div>
          )}
          <div className="between line">
            <span className="muted">{railLabel(rail)} fee (published schedule)</span>
            <b>{formatMoney(scheduledFee(rail))}</b>
          </div>
          {amount !== null ? (
            <div className="between line">
              <span className="muted">Estimated total</span>
              <b>{formatMoney(estimatedTotal(amount, rail))}</b>
            </div>
          ) : (
            <small>Enter an amount to see the estimated total.</small>
          )}
          <small>Relay confirms the fee and total when the request is submitted.</small>
        </div>
        {formError !== null && (
          <div className="field-error" role="alert">
            {formError}
          </div>
        )}
        <FormFooter>
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={pending}>
            {pending ? 'Submitting…' : editing ? 'Resubmit for approval' : 'Submit for approval'}
          </button>
        </FormFooter>
      </form>
    </Modal>
  );
}
