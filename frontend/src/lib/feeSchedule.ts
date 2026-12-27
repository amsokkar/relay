import type { Rail } from './types';

/**
 * Display-only published fee schedule for the payment form (Requirements
 * 1.5, 1.11). Relay's server owns every real fee and total: after submission
 * every screen shows the API's `fee` and `totalCommitment`. The form can only
 * show an "Estimated total" because no pre-submission pricing endpoint exists.
 */
export const FEE_SCHEDULE_CENTS: Record<Rail, number> = {
  ACH: 50,
  WIRE: 2500,
};

export function scheduledFee(rail: Rail): number {
  return FEE_SCHEDULE_CENTS[rail] / 100;
}

/** Integer-cents estimate (amount + scheduled fee) for display only. */
export function estimatedTotal(amount: number, rail: Rail): number {
  return (Math.round(amount * 100) + FEE_SCHEDULE_CENTS[rail]) / 100;
}

/** Method hint copy, informational only. */
export function deliveryEstimate(rail: Rail): string {
  return rail === 'WIRE' ? 'Same business day before cutoff' : '1–3 business days';
}
