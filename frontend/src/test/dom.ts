import { vi } from 'vitest';
import type { Perspective } from '@/lib/perspective';
import type {
  DuplicateWarning,
  Payment,
  PaymentStatus,
  StatusCounts,
  Vendor,
  Workspace,
} from '@/lib/types';

/**
 * Shared helpers for the jsdom component tests: browser API shims jsdom lacks,
 * payload fixtures, and a fake Relay API that records every request.
 */

/** Shims for APIs the app uses and jsdom does not implement. */
export function installDomShims(): void {
  const dialog = window.HTMLDialogElement?.prototype;
  if (dialog !== undefined) {
    dialog.showModal = function showModal(this: HTMLDialogElement) {
      this.setAttribute('open', '');
    };
    dialog.close = function close(this: HTMLDialogElement) {
      this.removeAttribute('open');
    };
  }
  window.matchMedia = ((query: string) => ({
    matches: false,
    media: query,
    onchange: null,
    addEventListener: () => undefined,
    removeEventListener: () => undefined,
    addListener: () => undefined,
    removeListener: () => undefined,
    dispatchEvent: () => false,
  })) as unknown as typeof window.matchMedia;
  window.scrollTo = (() => undefined) as typeof window.scrollTo;
}

export const SEED_STATUS_COUNTS: StatusCounts = {
  PENDING_APPROVAL: 3,
  CHANGES_REQUESTED: 2,
  PROCESSING: 0,
  UNCERTAIN: 0,
  COMPLETED: 15,
  REJECTED: 3,
  FAILED: 2,
  WITHDRAWN: 2,
};

export function paymentFixture(over: Partial<Payment> = {}): Payment {
  return {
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
    ...over,
  };
}

/** The role-scoped workspace the real API would return for the seeded scenario. */
export function workspaceFixture(
  perspective: Perspective,
  payments: Payment[],
  over: Partial<Workspace> = {},
): Workspace {
  const base: Workspace = {
    perspective,
    businessDate: '2026-12-26',
    businessZone: 'America/Los_Angeles',
    sessionGeneration: 4,
    filteredCount: payments.length,
    totalCount: 27,
    statusCounts: SEED_STATUS_COUNTS,
    payments,
  };
  return perspective === 'PREPARER'
    ? {
        ...base,
        attentionGroups: {
          counts: {
            needsAttention: 3,
            awaitingApproval: 3,
            changesRequested: 2,
            overdue: 1,
            dueToday: 1,
            dueSoon: 2,
            dueLater: 1,
          },
        },
        ...over,
      }
    : {
        ...base,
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
        ...over,
      };
}

export const VENDORS: Vendor[] = [
  { vendorCode: 'PACIFIC_EQUIPMENT', vendorName: 'Pacific Equipment' },
  { vendorCode: 'SUMMIT_ELECTRICAL', vendorName: 'Summit Electrical' },
];

export interface RecordedCall {
  readonly path: string;
  readonly search: string;
  readonly method: string;
  readonly perspective: string | null;
  readonly idempotencyKey: string | null;
  readonly body: Record<string, unknown> | null;
}

export type Override = (call: RecordedCall) => Response | Promise<Response> | undefined;

export interface FakeApi {
  readonly calls: RecordedCall[];
  /** Calls whose path (without query) equals the given path. */
  to(path: string): RecordedCall[];
  /** Replaces the per-role workspace payload served from now on. */
  serve(perspective: Perspective, workspace: Workspace): void;
  /** Warnings the duplicate preflight returns. */
  duplicates: DuplicateWarning[];
  /** Hook that may return a Response, or a promise of one for a delayed reply (or throw TypeError for a transport failure) for a call. */
  override: Override | undefined;
  /** Holds the GET /api/session response until released. */
  holdSession(): () => void;
}

export function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

/** Installs a fake fetch implementing the read endpoints and recording every request. */
export function installFakeApi(initial: Partial<Record<Perspective, Workspace>>): FakeApi {
  const served: Partial<Record<Perspective, Workspace>> = { ...initial };
  const calls: RecordedCall[] = [];
  let sessionGate: Promise<void> | null = null;
  const api: FakeApi = {
    calls,
    to: (path) => calls.filter((call) => call.path === path),
    serve: (perspective, workspace) => {
      served[perspective] = workspace;
    },
    duplicates: [],
    override: undefined,
    holdSession: () => {
      let release: () => void = () => undefined;
      sessionGate = new Promise<void>((resolve) => {
        release = resolve;
      });
      return release;
    },
  };
  globalThis.fetch = vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = new URL(String(input), 'http://relay.test');
    const headers = new Headers(init.headers);
    const call: RecordedCall = {
      path: url.pathname,
      search: url.search,
      method: init.method ?? 'GET',
      perspective: headers.get('X-Relay-Perspective'),
      idempotencyKey: headers.get('Idempotency-Key'),
      body: typeof init.body === 'string' ? (JSON.parse(init.body) as Record<string, unknown>) : null,
    };
    calls.push(call);
    const overridden = api.override?.(call);
    if (overridden !== undefined) {
      return overridden;
    }
    if (url.pathname === '/api/session') {
      if (sessionGate !== null) {
        await sessionGate;
      }
      return jsonResponse({ generation: 4, sessionExpired: false });
    }
    if (url.pathname === '/api/workspace') {
      const perspective = headers.get('X-Relay-Perspective') as Perspective;
      const workspace = served[perspective];
      return workspace === undefined ? jsonResponse({ code: 'FORBIDDEN_ROLE' }, 403) : jsonResponse(workspace);
    }
    if (url.pathname === '/api/vendors') {
      return jsonResponse(VENDORS);
    }
    if (url.pathname === '/api/payments/duplicate-check') {
      return jsonResponse({ warnings: api.duplicates });
    }
    return jsonResponse({ code: 'NOT_FOUND', message: `unexpected ${call.method} ${url.pathname}` }, 404);
  }) as typeof fetch;
  return api;
}

export function withStatus(payment: Payment, status: PaymentStatus): Payment {
  return { ...payment, status };
}
