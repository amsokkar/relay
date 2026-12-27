import { ApiError, TransportError } from './api';
import type { StaleCode } from './stale';
export const STALE_MESSAGE = 'Request changed. Review the latest version.';
export const RESET_ELSEWHERE_MESSAGE =
  'The demo was reset in another tab. Your action was not applied.';
export const UNREACHABLE_MESSAGE = 'Couldn’t reach Relay. Check your connection and try again.';
export const UNRESOLVED_MESSAGE =
  'We couldn’t confirm whether Relay received this request. It may or may not have gone through. Try again: retrying the same submission is safe and will not create a duplicate.';
export const FORBIDDEN_MESSAGE =
  'Your current role isn’t allowed to do this. Switch roles and try again.';
export const NOT_FOUND_MESSAGE =
  'We couldn’t find that. Your demo session may have been reset. Refresh the page and try again.';
export const IDEMPOTENCY_MESSAGE =
  'This submission was already sent with different details. Close the form and start a new request.';
export const SESSION_EXPIRED_MESSAGE = 'Your demo session expired. Starting a fresh workspace…';
export const GENERIC_MESSAGE = 'Something went wrong on our side. Please try again.';
export const VALIDATION_FALLBACK_MESSAGE = 'Some details need attention. Check the form and try again.';
export type ErrorOutcome =
  | { kind: 'stale'; message: string }
  | { kind: 'validation'; message: string; fieldErrors: Record<string, string> }
  | { kind: 'transport'; message: string }
  | { kind: 'other'; message: string };
/** Browser fetch rejections ("Failed to fetch", "NetworkError…", "Load failed"). */
const NETWORK_TYPE_ERROR = /fetch|network|load failed|aborted|connection/i;
function isConflictCode(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    (error.code === 'STALE_REVISION' ||
      error.code === 'INVALID_TRANSITION' ||
      error.code === 'STALE_WORKSPACE')
  );
}
/**
 * Classify a failed action and map it to user-facing wording. Raw error text
 * (fetch failures, status text, stack traces) never reaches the UI: the API
 * `message` is used only for 400 validation errors, as field messages.
 * STALE_REVISION and INVALID_TRANSITION mean the payment moved on: the UI
 * closes the dialog, refreshes, and mutates nothing.
 */
export function describeError(error: unknown): ErrorOutcome {
  if (error instanceof ApiError) {
    if (isConflictCode(error)) {
      return {
        kind: 'stale',
        message: error.code === 'STALE_WORKSPACE' ? RESET_ELSEWHERE_MESSAGE : STALE_MESSAGE,
      };
    }
    if (error.status === 400 && error.code === 'VALIDATION_ERROR') {
      const details = error.details as { fieldErrors?: unknown } | null | undefined;
      const fieldErrors: Record<string, string> = {};
      const raw = details?.fieldErrors;
      if (raw !== null && typeof raw === 'object') {
        for (const [key, value] of Object.entries(raw as Record<string, unknown>)) {
          if (typeof value === 'string') fieldErrors[key] = value;
        }
      }
      const messages = Object.values(fieldErrors);
      return {
        kind: 'validation',
        message: messages.length > 0 ? messages.join(' ') : VALIDATION_FALLBACK_MESSAGE,
        fieldErrors,
      };
    }
    if (error.status === 401 && error.code === 'SESSION_EXPIRED') {
      return { kind: 'other', message: SESSION_EXPIRED_MESSAGE };
    }
    if (error.status === 403) return { kind: 'other', message: FORBIDDEN_MESSAGE };
    if (error.status === 404) return { kind: 'other', message: NOT_FOUND_MESSAGE };
    if (error.status === 409 && error.code === 'IDEMPOTENCY_CONFLICT') {
      return { kind: 'other', message: IDEMPOTENCY_MESSAGE };
    }
    return { kind: 'other', message: GENERIC_MESSAGE };
  }
  // Mutation attempts exhausted: the server may or may not have processed it.
  if (error instanceof TransportError) {
    return { kind: 'transport', message: UNRESOLVED_MESSAGE };
  }
  // A raw fetch rejection (TypeError) from reads and preflights.
  if (error instanceof TypeError && NETWORK_TYPE_ERROR.test(error.message)) {
    return { kind: 'transport', message: UNREACHABLE_MESSAGE };
  }
  return { kind: 'other', message: GENERIC_MESSAGE };
}
/** Friendly text for any failure, for call sites that only display a message. */
export function friendlyMessage(error: unknown): string {
  return describeError(error).message;
}
/** The conflict code of a refused action; callers only ask after `kind === 'stale'`. */
export function staleCodeOf(error: unknown): StaleCode {
  if (error instanceof ApiError && error.code === 'INVALID_TRANSITION') return 'INVALID_TRANSITION';
  if (error instanceof ApiError && error.code === 'STALE_WORKSPACE') return 'STALE_WORKSPACE';
  return 'STALE_REVISION';
}

/** The shortfall (decimal string) of a 409 INSUFFICIENT_FUNDS decline, else null. */
export function insufficientFundsShortfall(error: unknown): string | null {
  if (!(error instanceof ApiError) || error.status !== 409 || error.code !== 'INSUFFICIENT_FUNDS') {
    return null;
  }
  const shortfall = (error.details as { shortfall?: unknown } | null | undefined)?.shortfall;
  return typeof shortfall === 'string' || typeof shortfall === 'number' ? String(shortfall) : '0';
}
