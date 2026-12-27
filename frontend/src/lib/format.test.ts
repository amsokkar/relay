import { describe, expect, it } from 'vitest';
import {
  addDays,
  avatarClass,
  dueLabel,
  formatDate,
  formatMoney,
  formatSignedMoney,
  formatTimestamp,
  historyRows,
  initials,
  statusLabel,
} from './format';
import { estimatedTotal, scheduledFee } from './feeSchedule';

describe('formatMoney', () => {
  it('formats thousands separators and two decimals', () => {
    expect(formatMoney(50025)).toBe('$50,025.00');
    expect(formatMoney(92550.5)).toBe('$92,550.50');
    expect(formatMoney(0.5)).toBe('$0.50');
  });

  it('formats numbers without trailing zeros and numeric strings from parsed values', () => {
    expect(formatMoney(40000)).toBe('$40,000.00');
    expect(formatMoney(9946.9)).toBe('$9,946.90');
    expect(formatMoney('1000.5')).toBe('$1,000.50');
    expect(formatSignedMoney(40000)).toBe('+$40,000.00');
  });
});

describe('status labels', () => {
  it('maps every status, with UNCERTAIN shown as Confirmation pending', () => {
    expect(statusLabel('UNCERTAIN')).toBe('Confirmation pending');
    expect(statusLabel('PENDING_APPROVAL')).toBe('Pending approval');
    expect(statusLabel('CHANGES_REQUESTED')).toBe('Changes requested');
    expect(statusLabel('PROCESSING')).toBe('Processing');
    expect(statusLabel('COMPLETED')).toBe('Completed');
    expect(statusLabel('REJECTED')).toBe('Rejected');
    expect(statusLabel('FAILED')).toBe('Failed');
    expect(statusLabel('WITHDRAWN')).toBe('Withdrawn');
  });
});

describe('due labels from classification and business date', () => {
  const today = '2026-12-26';
  it('labels overdue with the day count', () => {
    expect(dueLabel('OVERDUE', '2026-12-23', today)).toEqual({ text: 'Overdue 3d', tone: 'late' });
  });
  it('labels due today and due soon', () => {
    expect(dueLabel('DUE_TODAY', today, today).text).toBe('Due today');
    expect(dueLabel('DUE_SOON', '2026-12-29', today)).toEqual({ text: 'In 3 days', tone: 'soon' });
    expect(dueLabel('DUE_SOON', '2026-12-27', today).text).toBe('In 1 day');
  });
  it('shows the formatted date when there is no classification', () => {
    expect(dueLabel('NONE', '2026-12-23', today)).toEqual({ text: 'Dec 23', tone: 'plain' });
  });
});

describe('dates', () => {
  it('formats long and short dates from business dates', () => {
    expect(formatDate('2026-12-23', true)).toBe('Dec 23, 2026');
    expect(formatDate('2026-12-23')).toBe('Dec 23');
  });
  it('adds days to the business date for the shortcuts', () => {
    expect(addDays('2026-12-26', 1)).toBe('2026-12-27');
    expect(addDays('2026-12-26', 7)).toBe('2027-01-02');
  });
  it('renders timestamps in the business zone with PT', () => {
    expect(formatTimestamp('2026-12-26T09:40:00Z', 'America/Los_Angeles')).toBe(
      'Dec 26, 2026, 1:40 AM PT',
    );
  });
});

describe('history and avatars', () => {
  it('numbers versions across submitted/revised events and lists newest first', () => {
    const rows = historyRows([
      { kind: 'SUBMITTED', actorRole: 'PREPARER', createdAt: '2026-12-01T00:00:00Z' },
      { kind: 'CHANGES_REQUESTED', actorRole: 'APPROVER', reason: 'Fix PO', createdAt: '2026-12-02T00:00:00Z' },
      { kind: 'REVISED', actorRole: 'PREPARER', createdAt: '2026-12-03T00:00:00Z' },
    ]);
    expect(rows.map((r) => [r.actor, r.version, r.text])).toEqual([
      ['Sarah', 2, 'Resubmitted'],
      ['David', 1, 'Changes requested · Fix PO'],
      ['Sarah', 1, 'Submitted'],
    ]);
  });
  it('derives initials and a stable avatar class', () => {
    expect(initials('West Coast Materials')).toBe('WC');
    expect(avatarClass('PACIFIC_EQUIPMENT')).toBe(avatarClass('PACIFIC_EQUIPMENT'));
    expect(avatarClass('PACIFIC_EQUIPMENT')).toMatch(/^v[0-3]$/);
  });
});

describe('form fee schedule (display only)', () => {
  it('shows the published per-rail fee and an integer-cents estimate', () => {
    expect(scheduledFee('ACH')).toBe(0.5);
    expect(scheduledFee('WIRE')).toBe(25);
    expect(estimatedTotal(50000, 'WIRE')).toBe(50025);
    expect(estimatedTotal(0.1 + 0.2, 'ACH')).toBe(0.8);
  });
});
