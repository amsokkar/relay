import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { paymentFixture } from '@/test/dom';
import { PaymentDetail, showDepositTip, type DemoDeposit } from './PaymentDetail';

/** The insufficient-funds demo tip (I21) and the decision actions' position (I23). */
const unposted: DemoDeposit = { amount: 40000, posted: false };
// Coastal Logistics after both wires are approved: $30,000.50 against $22,450.00 available.
const short = paymentFixture({
  vendorName: 'Coastal Logistics',
  rail: 'ACH',
  amount: 30000,
  fee: 0.5,
  totalCommitment: 30000.5,
  projectedAvailableBalance: -7550.5,
  affordable: false,
});
const covered = paymentFixture({ projectedAvailableBalance: 34975, affordable: true });

const render = (over: Partial<Parameters<typeof PaymentDetail>[0]> = {}) =>
  renderToStaticMarkup(
    <PaymentDetail
      payment={short}
      perspective="APPROVER"
      zone="America/Los_Angeles"
      availableBalance={22450}
      demoDeposit={unposted}
      onAction={() => undefined}
      {...over}
    />,
  );

describe('insufficient-funds demo tip (I21)', () => {
  it('shows the API deposit amount when the unposted deposit would cover this payment', () => {
    const html = render();
    expect(html).toContain('Additional funds needed');
    expect(html).toContain('Demo tip:');
    expect(html).toContain('Open Demo scenarios to simulate the expected');
    expect(html).toContain('$40,000.00');
    // Secondary to the warning: it follows the "Leave pending" guidance inside the impact box.
    expect(html.indexOf('Leave pending until funds arrive.')).toBeLessThan(html.indexOf('Demo tip:'));
  });

  it('hides the tip once the deposit is posted, when the payment is affordable, or when it would not cover', () => {
    expect(showDepositTip(short, { amount: 40000, posted: true })).toBe(false);
    expect(showDepositTip(covered, unposted)).toBe(false);
    expect(showDepositTip(short, { amount: 5000, posted: false })).toBe(false);
    expect(showDepositTip(short, undefined)).toBe(false);
    expect(showDepositTip(short, unposted)).toBe(true);
    expect(render({ payment: covered })).not.toContain('Demo tip');
    const posted = { amount: 40000, posted: true };
    expect(render({ demoDeposit: posted })).not.toContain('Demo tip');
  });

  it('is never shown to Sarah or without demo controls', () => {
    expect(render({ perspective: 'PREPARER' })).not.toContain('Demo tip');
    expect(render({ demoDeposit: undefined })).not.toContain('Demo tip');
  });
});

describe('decision action placement (I23)', () => {
  it("puts David's actions after Payment impact and before Payment history, with figures intact", () => {
    const html = render({ payment: covered, demoDeposit: undefined });
    const impact = html.indexOf('Payment impact');
    const approve = html.indexOf('Approve &amp; send');
    const history = html.indexOf('Payment history');
    expect(impact).toBeGreaterThan(-1);
    expect(impact).toBeLessThan(approve);
    expect(approve).toBeLessThan(history);
    expect(html.indexOf('Reject')).toBeLessThan(history);
    expect(html.indexOf('Request changes')).toBeLessThan(history);
    for (const label of ['Payment amount', 'fee', 'Total debit', 'Available after approval']) {
      expect(html).toContain(label);
    }
  });

  it("puts Sarah's correction action before the history too", () => {
    const html = render({
      perspective: 'PREPARER',
      payment: paymentFixture({ status: 'CHANGES_REQUESTED',
        latestReviewReason: 'Please add the site number.' }),
    });
    expect(html.indexOf('Edit &amp; resubmit')).toBeLessThan(html.indexOf('Payment history'));
    expect(html).toContain('Please add the site number.');
  });
});
