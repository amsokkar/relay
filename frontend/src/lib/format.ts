import type { DueClassification, HistoryEvent, PaymentStatus, Revision } from './types';

/** Money is always formatted here from parsed numbers, never from raw strings. */
const usd = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' });

export function formatMoney(value: number | string): string {
  return usd.format(typeof value === 'string' ? Number(value) : value);
}

/** "+$40,000.00" for inflows. */
export function formatSignedMoney(value: number): string {
  return `+${formatMoney(value)}`;
}

const DAY_MS = 86_400_000;

/** "Dec 23" (short) or "Dec 23, 2026" (long) from a YYYY-MM-DD business date. */
export function formatDate(isoDate: string, long = false): string {
  return new Date(isoDate).toLocaleDateString('en-US', {
    timeZone: 'UTC',
    month: 'short',
    day: 'numeric',
    year: long ? 'numeric' : undefined,
  });
}

/** Whole days from the business date to the due date (negative = past due). */
export function daysUntil(dueDate: string, businessDate: string): number {
  return Math.round((Date.parse(dueDate) - Date.parse(businessDate)) / DAY_MS);
}

/** Add days to a YYYY-MM-DD business date (used for the form shortcuts). */
export function addDays(businessDate: string, days: number): string {
  return new Date(Date.parse(businessDate) + days * DAY_MS).toISOString().slice(0, 10);
}

export function formatTimestamp(instant: string, zone: string): string {
  return `${new Date(instant).toLocaleString('en-US', {
    timeZone: zone,
    dateStyle: 'medium',
    timeStyle: 'short',
  })} PT`;
}

export const STATUS_LABELS: Record<PaymentStatus, string> = {
  PENDING_APPROVAL: 'Pending approval',
  CHANGES_REQUESTED: 'Changes requested',
  PROCESSING: 'Processing',
  COMPLETED: 'Completed',
  REJECTED: 'Rejected',
  FAILED: 'Failed',
  WITHDRAWN: 'Withdrawn',
  UNCERTAIN: 'Confirmation pending',
};

export function statusLabel(status: string): string {
  return STATUS_LABELS[status as PaymentStatus] ?? status;
}

/** Prototype badge colour classes (s0..s7). */
const BADGE_CLASS: Record<PaymentStatus, string> = {
  WITHDRAWN: 's0',
  PENDING_APPROVAL: 's1',
  CHANGES_REQUESTED: 's2',
  PROCESSING: 's3',
  COMPLETED: 's4',
  REJECTED: 's5',
  FAILED: 's6',
  UNCERTAIN: 's7',
};

export function badgeClass(status: PaymentStatus): string {
  return BADGE_CLASS[status] ?? 's0';
}

export function railLabel(rail: string): string {
  return rail === 'WIRE' ? 'Wire' : rail;
}

export interface DueLabel {
  text: string;
  tone: 'late' | 'soon' | 'plain';
}

/** Due cell text from the API classification and business date. */
export function dueLabel(
  classification: DueClassification,
  dueDate: string,
  businessDate: string,
): DueLabel {
  const days = daysUntil(dueDate, businessDate);
  switch (classification) {
    case 'OVERDUE':
      return { text: `Overdue ${Math.abs(days)}d`, tone: 'late' };
    case 'DUE_TODAY':
      return { text: 'Due today', tone: 'soon' };
    case 'DUE_SOON':
      return {
        text: days <= 0 ? 'Due today' : days === 1 ? 'In 1 day' : `In ${days} days`,
        tone: 'soon',
      };
    default:
      return { text: formatDate(dueDate), tone: 'plain' };
  }
}

export function initials(name: string): string {
  return name
    .split(' ')
    .filter(Boolean)
    .map((part) => part[0])
    .join('')
    .slice(0, 2);
}

/** Stable avatar colour class (prototype v0..v3) from the vendor code. */
export function avatarClass(vendorCode: string): string {
  let sum = 0;
  for (const ch of vendorCode) {
    sum += ch.charCodeAt(0);
  }
  return `v${sum % 4}`;
}

const ACTOR_NAMES: Record<string, string> = {
  PREPARER: 'Sarah',
  APPROVER: 'David',
};

export interface HistoryRow {
  actor: string;
  version: number;
  at: string;
  text: string;
}

function eventText(event: HistoryEvent): string {
  const reason = event.reason ? ` · ${event.reason}` : '';
  switch (event.kind) {
    case 'SUBMITTED':
      return 'Submitted';
    case 'REVISED':
      return 'Resubmitted';
    case 'WITHDRAWN':
      return 'Withdrew request';
    case 'CHANGES_REQUESTED':
      return `Changes requested${reason}`;
    case 'REJECTED':
      return `Rejected${reason}`;
    case 'APPROVED':
      return 'Approved';
    case 'COMPLETED':
      return 'Completed';
    case 'FAILED':
      return 'Failed';
    default:
      return event.kind
        .toLowerCase()
        .replace(/_/g, ' ')
        .replace(/^./, (c) => c.toUpperCase());
  }
}

/**
 * History rows newest first. Events arrive chronologically; each
 * SUBMITTED/REVISED event starts the next version, and later events belong to
 * the version they follow.
 */
export function historyRows(events: HistoryEvent[]): HistoryRow[] {
  let version = 0;
  const rows = events.map((event): HistoryRow => {
    if (event.kind === 'SUBMITTED' || event.kind === 'REVISED') {
      version += 1;
    }
    return {
      actor: ACTOR_NAMES[event.actorRole] ?? 'Relay',
      version: Math.max(version, 1),
      at: event.createdAt,
      text: eventText(event),
    };
  });
  return rows.reverse();
}

/** One-line snapshot of a version, e.g. "Pacific Equipment · INV-1 · $5.00 · ACH · Dec 3, 2026". */
export function revisionSnapshot(revision: Revision): string {
  return [
    revision.vendorName,
    revision.invoiceNumber,
    formatMoney(revision.amount),
    railLabel(revision.rail),
    formatDate(revision.dueDate, true),
    revision.note,
  ]
    .filter(Boolean)
    .join(' · ');
}
