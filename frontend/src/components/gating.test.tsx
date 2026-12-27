import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { guideContent } from '@/lib/guide';
import type { Payment, Workspace } from '@/lib/types';
import { Header } from './Header';
import { PaymentDetail } from './PaymentDetail';
import { PaymentList } from './PaymentList';
import { defaultViewState } from '@/lib/viewState';
import { FundingBanner, SummaryStrip } from './SummaryStrip';

const payment = (over: Partial<Payment>): Payment => ({
  paymentId: 65,
  reference: 'RLY-65',
  status: 'PENDING_APPROVAL',
  currentRevisionId: 63,
  revisionNumber: 1,
  vendorCode: 'PACIFIC_EQUIPMENT',
  vendorName: 'Pacific Equipment',
  amount: 50000,
  fee: 25,
  totalCommitment: 50025,
  rail: 'WIRE',
  invoiceNumber: 'PE-2024-0142',
  dueDate: '2026-12-23',
  note: null,
  dueClassification: 'OVERDUE',
  overdue: true,
  revisionCount: 1,
  revisions: [],
  history: [{ kind: 'SUBMITTED', actorRole: 'PREPARER', createdAt: '2026-12-26T09:40:00Z' }],
  latestReviewReason: null,
  lastActivityAt: '2026-12-26T09:40:00Z',
  possibleDuplicates: [{ paymentId: 66, reference: 'RLY-66', status: 'PENDING_APPROVAL' }],
  ...over,
});

const statusCounts = {
  PENDING_APPROVAL: 3,
  CHANGES_REQUESTED: 2,
  PROCESSING: 0,
  UNCERTAIN: 0,
  COMPLETED: 15,
  REJECTED: 3,
  FAILED: 2,
  WITHDRAWN: 2,
};

const approver: Workspace = {
  perspective: 'APPROVER',
  businessDate: '2026-12-26',
  businessZone: 'America/Los_Angeles',
  sessionGeneration: 1,
  filteredCount: 27,
  totalCount: 27,
  statusCounts,
  payments: [],
  approverSummary: {
    availableBalance: 85000,
    pendingObligationsTotal: 92550.5,
    pendingCount: 3,
    expectedInflow: { amount: 40000, posted: false },
    fundingGap: 7550.5,
    shortfall: 7550.5,
    surplus: 0,
  },
  demoControlsAvailable: true,
};

const noop = () => undefined;

describe('Role gating', () => {
  it("shows David's three summary cards and the funding banner from API figures", () => {
    const html = renderToStaticMarkup(
      <>
        <SummaryStrip perspective="APPROVER" workspace={approver} onNavigate={noop} />
        <FundingBanner summary={approver.approverSummary} />
      </>,
    );
    expect(html).toContain('$85,000.00');
    expect(html).toContain('Operating checking •• 4821');
    expect(html).toContain('$92,550.50');
    expect(html).toContain('3 requests including fees');
    expect(html).toContain('+$40,000.00');
    expect(html).toContain('Excluded from available balance');
    expect(html).toContain('$7,550.50 short');
    const covered = renderToStaticMarkup(
      <FundingBanner summary={{ ...approver.approverSummary!, shortfall: 0, surplus: 32449.5 }} />,
    );
    expect(covered).toContain('All pending payments are covered.');
    expect(covered).toContain('$32,449.50');
  });
  it('offers David Reject, Request changes and Approve & send with the payment impact', () => {
    const html = renderToStaticMarkup(
      <PaymentDetail
        payment={payment({ projectedAvailableBalance: 34975, affordable: true })}
        perspective="APPROVER"
        zone="America/Los_Angeles"
        availableBalance={85000}
        onAction={noop}
      />,
    );
    expect(html).toContain('Reject');
    expect(html).toContain('Request changes');
    expect(html).toContain('Approve &amp; send');
    expect(html).toContain('Possible duplicate invoice · RLY-66');
    expect(html).toContain('Payment impact');
    expect(html).toContain('Available after approval');
    expect(html).toContain('$34,975.00');
  });
  it('shows Sarah no Approve, impact, or funds content on a pending payment', () => {
    const html = renderToStaticMarkup(
      <PaymentDetail
        payment={payment({ projectedAvailableBalance: 34975, affordable: true })}
        perspective="PREPARER"
        zone="America/Los_Angeles"
        onAction={noop}
      />,
    );
    expect(html).not.toMatch(/Approve|Payment impact|Available after approval|Additional funds/);
  });
  it("gives Sarah withdraw for pending and edit for changes requested, with no David-only content", () => {
    const pending = renderToStaticMarkup(
      <PaymentDetail payment={payment({})} perspective="PREPARER" zone="America/Los_Angeles" onAction={noop} />,
    );
    expect(pending).toContain('Withdraw request');
    expect(pending).not.toContain('Possible duplicate');
    expect(pending).not.toMatch(/Reject|Request changes/);
    const changes = renderToStaticMarkup(
      <PaymentDetail
        payment={payment({ status: 'CHANGES_REQUESTED', latestReviewReason: 'Fix the PO' })}
        perspective="PREPARER"
        zone="America/Los_Angeles"
        onAction={noop}
      />,
    );
    expect(changes).toContain('Edit &amp; resubmit');
    expect(changes).toContain('David Chen · Changes requested');
    expect(changes).toContain('Fix the PO');
  });

  it('offers no next step on terminal states', () => {
    for (const status of ['COMPLETED', 'REJECTED', 'WITHDRAWN', 'FAILED'] as const) {
      for (const perspective of ['PREPARER', 'APPROVER'] as const) {
        const html = renderToStaticMarkup(
          <PaymentDetail payment={payment({ status })} perspective={perspective} zone="America/Los_Angeles" onAction={noop} />,
        );
        expect(html).not.toContain('class="buttons actions"');
      }
    }
  });

  it('has both role choices and a Demo scenarios button only when provided', () => {
    const html = renderToStaticMarkup(<Header perspective="APPROVER" onSwitch={noop} onGuide={noop} />);
    expect(html).toContain('Sarah');
    expect(html).toContain('David');
    expect(html).toContain('Demo guide');
    expect(html).not.toContain('Demo scenarios');
    expect(
      renderToStaticMarkup(<Header perspective="APPROVER" onSwitch={noop} onGuide={noop} onScenarios={noop} />),
    ).toContain('Demo scenarios');
    expect(html).toContain('aria-pressed="true"');
  });

  it("keeps Sarah's summary and guide free of financial content", () => {
    const sarah: Workspace = {
      ...approver,
      perspective: 'PREPARER',
      approverSummary: undefined,
      attentionGroups: {
        counts: { needsAttention: 3, awaitingApproval: 3, changesRequested: 2, overdue: 1, dueToday: 1, dueSoon: 2, dueLater: 1 },
      },
    };
    const html = renderToStaticMarkup(
      <SummaryStrip perspective="PREPARER" workspace={sarah} onNavigate={noop} />,
    );
    expect(html).not.toContain('$');
    expect(html).toContain('Action required');
    expect(html).toContain('Past invoice due date');
    // David's role description ("check funds and approve payments") is shown to both roles; figures never are.
    const { personas, ...rest } = guideContent('PREPARER');
    expect(JSON.stringify(rest)).not.toMatch(/\$|balance|fund|shortfall|deposit|fee|total|approve/i);
    expect(JSON.stringify(personas)).not.toContain('$');
  });

  it('renders the payment list in API order verbatim for every perspective and sort', () => {
    const ids = [3, 1, 4, 2];
    const statuses = ['COMPLETED', 'CHANGES_REQUESTED', 'PENDING_APPROVAL', 'CHANGES_REQUESTED'] as const;
    const payments = ids.map((paymentId, i) => payment({ paymentId, status: statuses[i] }));
    for (const perspective of ['PREPARER', 'APPROVER'] as const) {
      for (const sort of ['PRIORITY', 'NEWEST', 'DUE_FIRST'] as const) {
        const html = renderToStaticMarkup(
          <PaymentList
            view={{ ...defaultViewState(perspective), sort }}
            workspace={{ ...approver, perspective, payments }}
            loading={false}
            error={null}
            selectedId={null}
            onSelect={() => {}}
            onChange={() => {}}
            onShowAll={() => {}}
            onRetry={() => {}}
          />,
        );
        const rendered = [...html.matchAll(/data-payment-id="(\d+)"/g)].map((m) => Number(m[1]));
        expect(rendered).toEqual(ids);
      }
    }
  });
  it('mentions the simulator only in the Approver guide', () => {
    const david = JSON.stringify(guideContent('APPROVER', approver.approverSummary, true));
    expect(david).toMatch(/lost confirmation/i);
    const sarah = JSON.stringify(guideContent('PREPARER', undefined, true));
    expect(sarah).not.toMatch(/lost confirmation|reset|failure|Demo scenarios/i);
  });
});
