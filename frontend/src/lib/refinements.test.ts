import { describe, expect, it } from 'vitest';
import { ApiError, TransportError } from './api';
import {
  FORBIDDEN_MESSAGE,
  GENERIC_MESSAGE,
  IDEMPOTENCY_MESSAGE,
  NOT_FOUND_MESSAGE,
  UNREACHABLE_MESSAGE,
  UNRESOLVED_MESSAGE,
  describeError,
  friendlyMessage,
} from './errors';
import { decideSelection, staleMessage, type StaleNotice } from './stale';
import { hasMoreToRight } from './tabHint';
const RAW = /failed to fetch|networkerror|load failed|typeerror|internal server error|at \w+ \(/i;
describe('friendly error mapping', () => {
  it('maps browser fetch rejections to the unreachable message, never raw text', () => {
    for (const text of ['Failed to fetch', 'NetworkError when attempting to fetch resource.', 'Load failed']) {
      const outcome = describeError(new TypeError(text));
      expect(outcome).toEqual({ kind: 'transport', message: UNREACHABLE_MESSAGE });
      expect(outcome.message).not.toMatch(RAW);
    }
  });
  it('explains an unresolved submission and that retrying is safe', () => {
    const message = friendlyMessage(new TransportError('Relay request to /api/payments failed', new TypeError('Failed to fetch')));
    expect(message).toBe(UNRESOLVED_MESSAGE);
    expect(message).toMatch(/may or may not/);
    expect(message).toMatch(/safe/);
    expect(message).toMatch(/duplicate/);
    expect(message).not.toMatch(RAW);
  });
  it('maps 403, 404, idempotency conflict, 5xx and unknown failures', () => {
    expect(friendlyMessage(new ApiError(403, 'FORBIDDEN_ROLE', 'A valid role perspective is required.'))).toBe(FORBIDDEN_MESSAGE);
    expect(friendlyMessage(new ApiError(404, 'NOT_FOUND', 'Resource not found.'))).toBe(NOT_FOUND_MESSAGE);
    expect(friendlyMessage(new ApiError(409, 'IDEMPOTENCY_CONFLICT', 'raw'))).toBe(IDEMPOTENCY_MESSAGE);
    for (const status of [500, 502, 503]) {
      expect(friendlyMessage(new ApiError(status, 'UNKNOWN', 'Internal Server Error'))).toBe(GENERIC_MESSAGE);
    }
    expect(friendlyMessage(new Error('boom at x (file.js:1)'))).toBe(GENERIC_MESSAGE);
    expect(friendlyMessage(new TypeError("Cannot read properties of undefined (reading 'x')"))).toBe(GENERIC_MESSAGE);
    expect(friendlyMessage('whatever')).toBe(GENERIC_MESSAGE);
  });
  it('keeps API field messages for 400 validation errors', () => {
    const outcome = describeError(
      new ApiError(400, 'VALIDATION_ERROR', 'Invalid.', { fieldErrors: { amount: 'Enter an amount above $0.00.' } }),
    );
    expect(outcome).toMatchObject({ kind: 'validation', message: 'Enter an amount above $0.00.' });
  });
  it('does not show the raw API message when a 400 has no field errors', () => {
    const outcome = describeError(new ApiError(400, 'VALIDATION_ERROR', 'A valid Idempotency-Key header is required.'));
    expect(outcome.message).not.toMatch(/Idempotency-Key/);
  });
});
const notice = (over: Partial<StaleNotice>): StaleNotice => ({
  paymentId: 65,
  vendorName: 'Pacific Equipment',
  reference: 'RLY-123',
  action: 'REJECT',
  code: 'STALE_REVISION',
  ...over,
});
describe('stale feedback', () => {
  it('names the payment, the action, says it was not applied, and why (newer version)', () => {
    const text = staleMessage(notice({ action: 'REQUEST_CHANGES' }), { status: 'PENDING_APPROVAL', visible: true });
    expect(text).toContain('Pacific Equipment · RLY-123');
    expect(text).toContain('Request changes was not applied');
    expect(text).toContain('A newer version is available');
  });
  it('states the current status for an invalid transition', () => {
    const text = staleMessage(notice({ action: 'WITHDRAW', code: 'INVALID_TRANSITION' }), {
      status: 'WITHDRAWN',
      visible: true,
    });
    expect(text).toContain('Withdraw was not applied');
    expect(text).toContain('now Withdrawn');
  });
  it('labels each attempted action', () => {
    const label = (action: StaleNotice['action']) =>
      staleMessage(notice({ action }), { status: undefined, visible: true });
    expect(label('RESUBMIT')).toContain('Resubmit was not applied');
    expect(label('REJECT')).toContain('Reject was not applied');
  });
  it('says where the payment went when it left the current view', () => {
    const text = staleMessage(notice({ action: 'RESUBMIT' }), { status: 'WITHDRAWN', visible: false });
    expect(text).toContain('It is now Withdrawn.');
  });
});
describe('selection retention', () => {
  it('keeps the selection while the payment is still listed', () => {
    expect(decideSelection(65, 65, [64, 65, 66])).toBe('keep');
  });
  it('releases the selection when the payment left the list', () => {
    expect(decideSelection(65, 65, [64, 66])).toBe('release');
  });
  it('leaves a different selection alone', () => {
    expect(decideSelection(64, 65, [64])).toBe('keep');
  });
});
describe('tab overflow hint', () => {
  it('shows only when tabs overflow and the end is not reached', () => {
    expect(hasMoreToRight(0, 300, 300)).toBe(false);
    expect(hasMoreToRight(0, 300, 520)).toBe(true);
    expect(hasMoreToRight(100, 300, 520)).toBe(true);
    expect(hasMoreToRight(220, 300, 520)).toBe(false);
  });
});
