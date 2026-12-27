import { useEffect, useRef, useState } from 'react';
import {
  avatarClass,
  dueLabel,
  formatMoney,
  initials,
  railLabel,
} from '@/lib/format';
import { friendlyMessage } from '@/lib/errors';
import type { Payment, Workspace } from '@/lib/types';
import {
  DUE_OPTIONS,
  RAIL_OPTIONS,
  SORT_OPTIONS,
  isCaughtUp,
  type DueFilter,
  type RailFilter,
  type SortOrder,
  type ViewState,
} from '@/lib/viewState';
import { StatusBadge } from './PaymentDetail';

interface PaymentListProps {
  view: ViewState;
  workspace: Workspace | undefined;
  loading: boolean;
  error: Error | null;
  selectedId: number | null;
  onSelect: (paymentId: number) => void;
  onChange: (patch: Partial<ViewState>) => void;
  onShowAll: () => void;
  onRetry: () => void;
}

function Skeleton() {
  return (
    <div role="status" aria-label="Loading payments">
      <div className="labels" aria-hidden="true">
        <span>Vendor / Invoice</span>
        <span>Status</span>
        <span className="due">Due</span>
        <span className="end">Amount</span>
      </div>
      {[0, 1, 2, 3, 4].map((i) => (
        <div className="skelrow" key={i} aria-hidden="true">
          <span className="vendor">
            <span className="avatar" />
            <span style={{ flex: 1 }}>
              <div className="skel" />
              <div className="skel xs" style={{ marginTop: 6 }} />
            </span>
          </span>
          <span>
            <div className="skel sm" />
          </span>
          <span>
            <div className="skel sm" />
          </span>
          <span>
            <div className="skel xs" style={{ marginLeft: 'auto' }} />
          </span>
        </div>
      ))}
    </div>
  );
}

export function PaymentRow({
  payment,
  selected,
  businessDate,
  onSelect,
}: {
  payment: Payment;
  selected: boolean;
  businessDate: string;
  onSelect: (paymentId: number) => void;
}) {
  const due = dueLabel(payment.dueClassification, payment.dueDate, businessDate);
  return (
    <button
      type="button"
      className={`item${selected ? ' selected' : ''}`}
      aria-current={selected ? 'true' : undefined}
      data-payment-id={payment.paymentId}
      onClick={() => onSelect(payment.paymentId)}
    >
      <span className="vendor">
        <span className={`avatar ${avatarClass(payment.vendorCode)}`} aria-hidden="true">
          {initials(payment.vendorName)}
        </span>
        <span className="wrap">
          {payment.vendorName}
          <small>
            {payment.invoiceNumber} · {railLabel(payment.rail)}
          </small>
        </span>
      </span>
      <span>
        <StatusBadge status={payment.status} />
      </span>
      <small className="due">
        {due.tone === 'plain' ? due.text : <span className={due.tone === 'late' ? 'late' : 'soon'}>{due.text}</span>}
      </small>
      <span className="end">{formatMoney(payment.amount)}</span>
      <span className="arrow" aria-hidden="true">
        ›
      </span>
    </button>
  );
}

/** List card: controls row, column labels, rows, and loading / empty / error states. */
export function PaymentList({
  view,
  workspace,
  loading,
  error,
  selectedId,
  onSelect,
  onChange,
  onShowAll,
  onRetry,
}: PaymentListProps) {
  const [text, setText] = useState(view.q);
  const pushed = useRef(view.q);
  const timer = useRef<number | undefined>(undefined);

  useEffect(() => {
    if (view.q !== pushed.current) {
      pushed.current = view.q;
      setText(view.q);
    }
  }, [view.q]);

  useEffect(() => () => window.clearTimeout(timer.current), []);

  function onSearch(value: string) {
    setText(value);
    window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => {
      pushed.current = value;
      onChange({ q: value });
    }, 250);
  }

  let body: React.ReactNode;
  if (workspace === undefined && error !== null) {
    body = (
      <div className="empty" role="alert">
        <h2>Couldn’t load payments</h2>
        <p>{friendlyMessage(error)}</p>
        <button type="button" className="primary" onClick={onRetry}>
          Try again
        </button>
      </div>
    );
  } else if (workspace === undefined || loading) {
    body = <Skeleton />;
  } else if (workspace.payments.length === 0) {
    const caughtUp = isCaughtUp(view, workspace);
    body = (
      <div className="empty">
        <h2>{caughtUp ? 'You’re all caught up.' : 'No matching payments'}</h2>
        {caughtUp && <p>No requests are waiting for your approval.</p>}
        <button type="button" onClick={onShowAll}>
          View all payments
        </button>
      </div>
    );
  } else {
    body = (
      <>
        <div className="labels">
          <span>Vendor / Invoice</span>
          <span>Status</span>
          <span className="due">Due</span>
          <span className="end">Amount</span>
        </div>
        {workspace.payments.map((payment) => (
          <PaymentRow
            key={payment.paymentId}
            payment={payment}
            selected={payment.paymentId === selectedId}
            businessDate={workspace.businessDate}
            onSelect={onSelect}
          />
        ))}
      </>
    );
  }

  return (
    <section className="card" aria-label="Payments">
      <div className="ctrl">
        <input
          type="search"
          aria-label="Search payments"
          placeholder="Search vendor, invoice or ID"
          value={text}
          onChange={(e) => onSearch(e.target.value)}
        />
        <select
          aria-label="Method"
          value={view.rail}
          onChange={(e) => onChange({ rail: e.target.value as RailFilter })}
        >
          {RAIL_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
        <select
          aria-label="Due date"
          value={view.due}
          onChange={(e) => onChange({ due: e.target.value as DueFilter })}
        >
          {DUE_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
        <select
          aria-label="Sort"
          value={view.sort}
          onChange={(e) => onChange({ sort: e.target.value as SortOrder })}
        >
          {SORT_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </div>
      <div id="list">{body}</div>
    </section>
  );
}
