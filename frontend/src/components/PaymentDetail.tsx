import {
  badgeClass,
  formatDate,
  formatMoney,
  formatTimestamp,
  historyRows,
  railLabel,
  revisionSnapshot,
  statusLabel,
} from '@/lib/format';
import { deliveryEstimate } from '@/lib/feeSchedule';
import type { Perspective } from '@/lib/perspective';
import type { Payment } from '@/lib/types';

export function StatusBadge({ status }: { status: Payment['status'] }) {
  return <span className={`badge ${badgeClass(status)}`}>{statusLabel(status)}</span>;
}

function Line({ label, value }: { label: string; value: string }) {
  return (
    <div className="between line">
      <span className="muted">{label}</span>
      <b>{value}</b>
    </div>
  );
}

/** Reason box shown to both roles for Changes requested and Rejected payments. */
export function ReviewComment({ payment }: { payment: Payment }) {
  if (
    payment.latestReviewReason === null ||
    payment.latestReviewReason === '' ||
    (payment.status !== 'CHANGES_REQUESTED' && payment.status !== 'REJECTED')
  ) {
    return null;
  }
  return (
    <div className="comment">
      <b>David Chen · {statusLabel(payment.status)}</b>
      <p>{payment.latestReviewReason}</p>
    </div>
  );
}

interface HistoryProps {
  payment: Payment;
  zone: string;
  /** Open by default (used when inspecting an existing payment). */
  open?: boolean;
}

/** Collapsed, expandable payment history with prior versions. */
export function PaymentHistory({ payment, zone, open }: HistoryProps) {
  const rows = historyRows(payment.history);
  const prior = payment.revisions.filter((r) => r.revisionId !== payment.currentRevisionId);
  return (
    <details open={open}>
      <summary>Payment history ({rows.length})</summary>
      {rows.map((row, index) => (
        <div className="event" key={`${row.at}-${index}`}>
          <b>
            {row.actor} · v{row.version}
          </b>
          <small>{formatTimestamp(row.at, zone)}</small>
          {row.text}
        </div>
      ))}
      {prior.length > 0 && (
        <div className="lines-sm">
          {[...prior]
            .sort((a, b) => b.revisionNumber - a.revisionNumber)
            .map((revision) => (
              <details key={revision.revisionId}>
                <summary>Version {revision.revisionNumber}</summary>
                <div className="sub-event">{revisionSnapshot(revision)}</div>
              </details>
            ))}
        </div>
      )}
    </details>
  );
}

/** The Approver's expected deposit, offered as a demo tip while it is still unposted. */
export interface DemoDeposit {
  amount: number;
  posted: boolean;
}

/**
 * Show the demo tip only when this payment is unaffordable, the expected deposit is
 * unposted, and the deposit would cover this payment's own shortfall. An aggregate
 * shortfall across pending payments never shows it on its own.
 */
export function showDepositTip(payment: Payment, deposit?: DemoDeposit): boolean {
  if (deposit === undefined || deposit.posted || payment.affordable !== false) return false;
  const shortfall = Math.abs(payment.projectedAvailableBalance ?? 0);
  return shortfall > 0 && deposit.amount >= shortfall;
}

/** David's "Payment impact" box. The bar is display only; every figure is from the API. */
function ImpactBox({
  payment,
  availableBalance,
  demoDeposit,
}: {
  payment: Payment;
  availableBalance?: number;
  demoDeposit?: DemoDeposit;
}) {
  const projected = payment.projectedAvailableBalance ?? 0;
  const short = payment.affordable === false;
  const width =
    availableBalance !== undefined && availableBalance > 0
      ? Math.min(100, (payment.totalCommitment / availableBalance) * 100)
      : 100;
  return (
    <div className={short ? 'impact short' : 'impact'}>
      <b>Payment impact</b>
      <div className="bar">
        <i style={{ width: `${width}%` }} />
      </div>
      <Line
        label={short ? 'Additional funds needed' : 'Available after approval'}
        value={formatMoney(short ? Math.abs(projected) : projected)}
      />
      <small>
        {short
          ? 'Leave pending until funds arrive.'
          : `Includes the ${formatMoney(payment.fee)} fee.`}
      </small>
      {demoDeposit !== undefined && showDepositTip(payment, demoDeposit) && (
        <small className="demo-tip">
          <b>Demo tip:</b> Open Demo scenarios to simulate the expected{' '}
          {formatMoney(demoDeposit.amount)} deposit.
        </small>
      )}
    </div>
  );
}

export type DetailAction = 'WITHDRAW' | 'EDIT' | 'REQUEST_CHANGES' | 'REJECT' | 'APPROVE' | 'VERIFY';

interface DetailProps {
  payment: Payment;
  perspective: Perspective;
  zone: string;
  /** Narrow viewport drawer: shows the back button. */
  onBack?: () => void;
  onAction: (action: DetailAction, trigger: HTMLElement) => void;
  /** Approver's available balance, for the display-only impact bar. */
  availableBalance?: number;
  /** Feedback shown at the top of the pane (e.g. a refused, not-applied action). */
  notice?: React.ReactNode;
  /** Approver only, when demo controls exist: the expected deposit for the demo tip. */
  demoDeposit?: DemoDeposit;
}

/**
 * Detail pane content, shared by the sticky desktop panel and the narrow
 * drawer. Sarah withdraws or edits and resubmits; David approves, requests
 * changes, or rejects. Approve is disabled when the API says it is not
 * affordable; the server stays authoritative.
 */
export function PaymentDetail({
  payment,
  perspective,
  zone,
  onBack,
  onAction,
  availableBalance,
  notice,
  demoDeposit,
}: DetailProps) {
  const pending = payment.status === 'PENDING_APPROVAL';
  const duplicates = perspective === 'APPROVER' && pending ? (payment.possibleDuplicates ?? []) : [];
  const act = (action: DetailAction) => (event: React.MouseEvent<HTMLButtonElement>) =>
    onAction(action, event.currentTarget);

  let actions: React.ReactNode = null;
  if (perspective === 'PREPARER') {
    if (pending) {
      actions = (
        <button type="button" onClick={act('WITHDRAW')}>
          Withdraw request
        </button>
      );
    } else if (payment.status === 'CHANGES_REQUESTED') {
      actions = (
        <button type="button" className="primary" onClick={act('EDIT')}>
          Edit &amp; resubmit
        </button>
      );
    }
  } else if (payment.status === 'UNCERTAIN') {
    actions = (
      <button type="button" className="primary" onClick={act('VERIFY')}>
        Check payment status
      </button>
    );
  } else if (pending) {
    actions = (
      <>
        <button type="button" className="red" onClick={act('REJECT')}>
          Reject
        </button>
        <button type="button" onClick={act('REQUEST_CHANGES')}>
          Request changes
        </button>
        <button
          type="button"
          className="primary"
          disabled={payment.affordable === false}
          onClick={act('APPROVE')}
        >
          Approve &amp; send
        </button>
      </>
    );
  }

  return (
    <div className="pad wrap detail">
      {onBack !== undefined && (
        <button type="button" className="link" onClick={onBack}>
          ‹ Payments
        </button>
      )}
      {notice}
      <div className="between">
        <span className="cap muted">
          {payment.reference} · v{payment.revisionNumber}
        </span>
        <StatusBadge status={payment.status} />
      </div>
      <h2 style={{ margin: '10px 0 2px' }}>{payment.vendorName}</h2>
      <small>
        {payment.invoiceNumber}
        {payment.note ? ` · ${payment.note}` : ''}
      </small>
      <ReviewComment payment={payment} />
      {duplicates.length > 0 && (
        <div className="warn">
          Possible duplicate invoice · {duplicates.map((d) => d.reference).join(', ')}
        </div>
      )}
      <hr />
      <Line label="Invoice due" value={formatDate(payment.dueDate, true)} />
      <Line label="Payment amount" value={formatMoney(payment.amount)} />
      <Line label={`${railLabel(payment.rail)} fee`} value={formatMoney(payment.fee)} />
      <Line label="Total debit" value={formatMoney(payment.totalCommitment)} />
      {pending && (
        <Line label="Estimated delivery after approval" value={deliveryEstimate(payment.rail)} />
      )}
      {perspective === 'APPROVER' && pending && payment.projectedAvailableBalance !== undefined && (
        <ImpactBox payment={payment} availableBalance={availableBalance} demoDeposit={demoDeposit} />
      )}
      {payment.status === 'PROCESSING' && (
        <div className="comment">Processing · Waiting for confirmation.</div>
      )}
      {payment.status === 'UNCERTAIN' && (
        <div className="warn">
          Confirmation pending.{' '}
          {perspective === 'APPROVER'
            ? 'Funds remain reserved. Check the original payment status before taking further action.'
            : 'David can check the payment status.'}
        </div>
      )}
      {/* Decision actions sit above the history so they stay reachable on laptop screens. */}
      {actions !== null && <div className="buttons actions">{actions}</div>}
      <PaymentHistory payment={payment} zone={zone} />
    </div>
  );
}
