import type { Perspective } from './perspective';

/** API payload shapes for GET /api/workspace and the payment mutations. */
export type PaymentStatus =
  | 'PENDING_APPROVAL'
  | 'CHANGES_REQUESTED'
  | 'PROCESSING'
  | 'UNCERTAIN'
  | 'COMPLETED'
  | 'REJECTED'
  | 'FAILED'
  | 'WITHDRAWN';

export type Rail = 'ACH' | 'WIRE';
export type DueClassification = 'OVERDUE' | 'DUE_TODAY' | 'DUE_SOON' | 'NONE';

export interface Revision {
  revisionNumber: number;
  revisionId: number;
  createdAt: string;
  vendorName: string;
  invoiceNumber: string;
  amount: number;
  rail: Rail;
  dueDate: string;
  note: string | null;
}

export interface HistoryEvent {
  kind: string;
  actorRole: string;
  reason?: string | null;
  createdAt: string;
  detail?: Record<string, unknown> | null;
}

export interface PossibleDuplicate {
  paymentId: number;
  reference: string;
  status: PaymentStatus;
}

export interface Payment {
  paymentId: number;
  reference: string;
  status: PaymentStatus;
  currentRevisionId: number;
  revisionNumber: number;
  vendorCode: string;
  vendorName: string;
  amount: number;
  fee: number;
  totalCommitment: number;
  rail: Rail;
  invoiceNumber: string;
  dueDate: string;
  note: string | null;
  dueClassification: DueClassification;
  overdue: boolean;
  revisionCount: number;
  revisions: Revision[];
  history: HistoryEvent[];
  latestReviewReason: string | null;
  lastActivityAt: string;
  possibleDuplicates?: PossibleDuplicate[];
  /** Approver only, PENDING_APPROVAL payments only. */
  projectedAvailableBalance?: number;
  affordable?: boolean;
}

export type StatusCounts = Record<PaymentStatus, number>;

export interface AttentionGroups {
  counts: {
    needsAttention: number;
    awaitingApproval: number;
    changesRequested: number;
    overdue: number;
    dueToday: number;
    dueSoon: number;
    dueLater: number;
  };
}

export interface ApproverSummary {
  availableBalance: number;
  /** Signed: pending total minus available balance. */
  fundingGap: number;
  shortfall: number;
  surplus: number;
  pendingObligationsTotal: number;
  pendingCount: number;
  expectedInflow: { amount: number; posted: boolean };
  /** Approver only: how the next approved payment will be processed. */
  nextOutcome?: OutcomeMode;
}
export type OutcomeMode = 'NORMAL' | 'FAILURE' | 'UNCERTAIN_SUCCESS' | 'UNCERTAIN_FAILURE';
/** A Confirmation-pending payment's predetermined result (Demo scenarios panel only). */
export interface PendingResolution {
  paymentId: number;
  resolution: 'SUCCESS' | 'FAILURE';
}

export interface Workspace {
  perspective: Perspective;
  businessDate: string;
  businessZone: string;
  sessionGeneration: number;
  filteredCount: number;
  totalCount: number;
  statusCounts: StatusCounts;
  payments: Payment[];
  attentionGroups?: AttentionGroups;
  approverSummary?: ApproverSummary;
  /** Approver only: the demo scenarios panel may be shown. */
  demoControlsAvailable?: boolean;
  /** Approver only: simulator data, rendered only inside the Demo scenarios panel. */
  demo?: { pendingResolutions: PendingResolution[] };
}

export interface Vendor {
  vendorCode: string;
  vendorName: string;
}

export interface DuplicateWarning {
  paymentId: number;
  vendorName: string;
  invoiceNumber: string;
  status: PaymentStatus;
}

/** Fields every payment mutation response carries (submit returns a slimmer DTO than withdraw/review). */
export interface PaymentResult {
  paymentId: number;
  status: PaymentStatus;
  vendorName: string;
  /** True when the server replayed a stored outcome for a repeated operation key. */
  replayed?: boolean;
  /**
   * Replays only: the payment's present, role-scoped state (null when the role
   * can no longer see it). Present-state notifications use this, not `status`.
   */
  current?: Payment | null;
}

export interface PaymentDraft {
  vendorCode: string;
  invoiceNumber: string;
  amount: number;
  rail: Rail;
  dueDate: string;
  note?: string;
}
