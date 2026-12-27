import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { defaultViewState } from '@/lib/viewState';
import { paymentFixture, workspaceFixture } from '@/test/dom';
import { PaymentList } from './PaymentList';
import { SummaryStrip } from './SummaryStrip';

/**
 * Attention-group and summary-count rendering for Sarah (Requirements 4.2,
 * 11.14-11.17): the four cards show Changes requested, Pending approval,
 * Overdue, and Completed exactly as the workspace payload counts them.
 */

function stats(html: string): Record<string, { value: string; sub: string }> {
  const out: Record<string, { value: string; sub: string }> = {};
  for (const match of html.matchAll(
    /<small>([^<]*)<\/small><div class="num">([^<]*)<\/div><small>([^<]*)<\/small>/g,
  )) {
    out[match[1]] = { value: match[2], sub: match[3] };
  }
  return out;
}

const noop = () => undefined;

describe("Sarah's summary and attention groups", () => {
  it('shows 2 changes requested, 3 pending approval, the overdue count, and 15 completed', () => {
    const workspace = workspaceFixture('PREPARER', [paymentFixture()]);
    const html = renderToStaticMarkup(<SummaryStrip perspective="PREPARER" workspace={workspace} onNavigate={noop} />);
    expect(stats(html)).toEqual({
      'Changes requested': { value: '2', sub: 'Action required' },
      'Pending approval': { value: '3', sub: 'With David' },
      Overdue: { value: '1', sub: 'Past invoice due date' },
      Completed: { value: '15', sub: 'Payments sent' },
    });
  });

  it('renders each figure from the payload, not from constants', () => {
    const workspace = workspaceFixture('PREPARER', [], {
      statusCounts: { ...workspaceFixture('PREPARER', []).statusCounts, CHANGES_REQUESTED: 7, PENDING_APPROVAL: 0, COMPLETED: 41 },
      attentionGroups: {
        counts: { needsAttention: 7, awaitingApproval: 0, changesRequested: 7, overdue: 12, dueToday: 0, dueSoon: 0, dueLater: 0 },
      },
    });
    const parsed = stats(renderToStaticMarkup(<SummaryStrip perspective="PREPARER" workspace={workspace} onNavigate={noop} />));
    expect([parsed['Changes requested'].value, parsed['Pending approval'].value, parsed.Overdue.value, parsed.Completed.value]).toEqual([
      '7',
      '0',
      '12',
      '41',
    ]);
  });

  it('shows placeholders, never zeros, before the workspace loads', () => {
    const parsed = stats(renderToStaticMarkup(<SummaryStrip perspective="PREPARER" workspace={undefined} onNavigate={noop} />));
    expect(Object.values(parsed).map((s) => s.value)).toEqual(['\u2014', '\u2014', '\u2014', '\u2014']);
  });

  it('contains no financial figure or dollar sign in the Preparer summary', () => {
    const workspace = workspaceFixture('PREPARER', [paymentFixture()]);
    const html = renderToStaticMarkup(<SummaryStrip perspective="PREPARER" workspace={workspace} onNavigate={noop} />);
    expect(html).not.toMatch(/\$|balance|shortfall|deposit/i);
  });

  it('marks overdue rows in the list with the late label from the due classification', () => {
    const rows = [
      paymentFixture({ paymentId: 1, dueClassification: 'OVERDUE', dueDate: '2026-12-23' }),
      paymentFixture({ paymentId: 2, dueClassification: 'DUE_TODAY', dueDate: '2026-12-26', overdue: false }),
      paymentFixture({ paymentId: 3, dueClassification: 'DUE_SOON', dueDate: '2026-12-30', overdue: false }),
      paymentFixture({ paymentId: 4, dueClassification: 'NONE', dueDate: '2027-02-01', overdue: false }),
    ];
    const html = renderToStaticMarkup(
      <PaymentList
        view={defaultViewState('PREPARER')}
        workspace={workspaceFixture('PREPARER', rows)}
        loading={false}
        error={null}
        selectedId={null}
        onSelect={noop}
        onChange={noop}
        onShowAll={noop}
        onRetry={noop}
      />,
    );
    const due = (id: number) => html.split(`data-payment-id="${id}"`)[1].split('</button>')[0];
    expect(due(1)).toContain('class="late"');
    expect(due(2)).toContain('class="soon"');
    expect(due(3)).toContain('class="soon"');
    expect(due(4)).not.toMatch(/class="(late|soon)"/);
  });
});
