import { formatMoney, formatSignedMoney } from '@/lib/format';
import type { Perspective } from '@/lib/perspective';
import type { ApproverSummary, Workspace } from '@/lib/types';
import type { DueFilter, TabId } from '@/lib/viewState';

interface StatProps {
  label: string;
  value: string;
  sub: string;
  onClick?: () => void;
}

function Stat({ label, value, sub, onClick }: StatProps) {
  const body = (
    <>
      <small>{label}</small>
      <div className="num">{value}</div>
      <small>{sub}</small>
    </>
  );
  return onClick === undefined ? (
    <div className="stat">{body}</div>
  ) : (
    <button type="button" className="stat" onClick={onClick}>
      {body}
    </button>
  );
}

interface SummaryStripProps {
  perspective: Perspective;
  workspace: Workspace | undefined;
  onNavigate: (tab: TabId, due?: DueFilter) => void;
}

/**
 * Joined summary cards. Every figure comes from the workspace payload; the
 * client never computes balances, shortfalls, or projections.
 */
export function SummaryStrip({ perspective, workspace, onNavigate }: SummaryStripProps) {
  const pending = '—';
  if (perspective === 'PREPARER') {
    const counts = workspace?.statusCounts;
    const overdue = workspace?.attentionGroups?.counts.overdue;
    return (
      <section className="stats" aria-label="Summary" aria-busy={workspace === undefined}>
        <Stat
          label="Changes requested"
          value={counts ? String(counts.CHANGES_REQUESTED) : pending}
          sub="Action required"
          onClick={() => onNavigate('changes')}
        />
        <Stat
          label="Pending approval"
          value={counts ? String(counts.PENDING_APPROVAL) : pending}
          sub="With David"
          onClick={() => onNavigate('pending')}
        />
        <Stat
          label="Overdue"
          value={overdue === undefined ? pending : String(overdue)}
          sub="Past invoice due date"
          onClick={() => onNavigate('all', 'overdue')}
        />
        <Stat
          label="Completed"
          value={counts ? String(counts.COMPLETED) : pending}
          sub="Payments sent"
          onClick={() => onNavigate('completed')}
        />
      </section>
    );
  }
  const summary = workspace?.approverSummary;
  const posted = summary?.expectedInflow.posted === true;
  return (
    <section className="stats" aria-label="Summary" aria-busy={workspace === undefined}>
      <Stat
        label="Available balance"
        value={summary ? formatMoney(summary.availableBalance) : pending}
        sub="Operating checking •• 4821"
      />
      <Stat
        label="Awaiting approval"
        value={summary ? formatMoney(summary.pendingObligationsTotal) : pending}
        sub={
          summary
            ? `${summary.pendingCount} ${summary.pendingCount === 1 ? 'request' : 'requests'} including fees`
            : 'Including fees'
        }
        onClick={() => onNavigate('needs')}
      />
      <Stat
        label={posted ? 'Deposit received' : 'Expected tomorrow'}
        value={summary ? formatSignedMoney(summary.expectedInflow.amount) : pending}
        sub={posted ? 'Included in available balance' : 'Excluded from available balance'}
      />
    </section>
  );
}

/** Funding banner for David while payments are pending; figures come from the API. */
export function FundingBanner({ summary }: { summary: ApproverSummary | undefined }) {
  if (summary === undefined || summary.pendingCount <= 0) return null;
  return summary.shortfall > 0 ? (
    <div className="warn">
      <b>{formatMoney(summary.shortfall)} short</b> if you approve all pending payments. Review due
      dates before sending.
    </div>
  ) : (
    <div className="warn ok">
      <b>All pending payments are covered.</b> {formatMoney(summary.surplus)} would remain after
      approval.
    </div>
  );
}
