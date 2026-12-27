import { formatMoney } from './format';
import type { Perspective } from './perspective';
import type { ApproverSummary } from './types';

/**
 * Demo guide / first-visit introduction copy (Requirement 11.24). Kept in one
 * module so later increments can extend it. Content describes only what this
 * build can do, and the Preparer variant carries no financial content.
 */
export interface GuideContent {
  heading: string;
  lead: string;
  /** Sarah only: David's side is described by his persona row and the scenario box. */
  roleNote: { title: string; body: string } | null;
  /** David only: the starting scenario, from the API figures. */
  scenario: { title: string; body: string; hint: string | null } | null;
  personas: { initials: string; avatar: string; name: string; summary: string }[];
  footer: string;
}

const PERSONAS = [
  {
    initials: 'DC',
    avatar: 'v3',
    name: 'David Chen · Owner',
    summary: 'Review requests, check funds and approve payments.',
  },
  {
    initials: 'SM',
    avatar: 'v2',
    name: 'Sarah Mitchell · Accountant',
    summary: 'Prepare payments, track progress, correct returned requests or withdraw them.',
  },
];

export function guideContent(
  perspective: Perspective,
  summary?: ApproverSummary,
  demoControls = false,
): GuideContent {
  const roleNote =
    perspective === 'APPROVER'
      ? null
      : {
          title: 'Your side as Sarah',
          body:
            'Create a new payment, follow its status, and edit and resubmit anything David sends back. ' +
            'You can also withdraw a request that is still pending.',
        };
  const scenario =
    perspective === 'APPROVER' && summary !== undefined
      ? {
          title: 'Starting scenario',
          body:
            `${summary.pendingCount} ${summary.pendingCount === 1 ? 'request totals' : 'requests total'} ` +
            `${formatMoney(summary.pendingObligationsTotal)} including fees. ` +
            `${formatMoney(summary.availableBalance)} is available. ` +
            (summary.expectedInflow.posted
              ? `The ${formatMoney(summary.expectedInflow.amount)} deposit has posted.`
              : `A ${formatMoney(summary.expectedInflow.amount)} deposit is expected tomorrow.`),
          hint: !demoControls
            ? null
            : summary.expectedInflow.posted
              ? 'Open Demo scenarios in the header to try a lost confirmation or reset the demo.'
              : 'Review the due dates. Open Demo scenarios in the header to post the deposit, try a lost confirmation, or reset the demo.',
        }
      : null;
  return {
    heading: 'Which payments can wait?',
    lead: 'Pacific Coast Construction pays its vendors through Relay. Try both sides of the request process.',
    roleNote,
    scenario,
    personas: PERSONAS,
    footer: 'Switch roles anytime. All payments are simulated.',
  };
}
