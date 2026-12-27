import { getPerspective } from './perspective';
import {
  TransportError,
  executeMutation,
  type MutationContext,
} from './operationKeys';

/**
 * Relay API client (Requirements 4.5, 4.6, 2.7).
 *
 * Every call carries the tab's Role Perspective as the
 * `X-Relay-Perspective` header; the backend validates it, authorizes the
 * command, and assembles the role-scoped response. Mutating calls go through
 * `apiMutate`, which runs one guarded attempt sequence per action under the
 * action's single operation key, reused across double-clicks and retries.
 */

/** Error shape mirroring the backend's `{ code, message, details }` envelope. */
export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly details: unknown;

  constructor(status: number, code: string, message: string, details?: unknown) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.details = details;
  }
}

export { TransportError };

/** Bounded automatic retries for genuine transport failures only. */
const TRANSPORT_RETRIES = 2;

async function toApiError(response: Response): Promise<ApiError> {
  let payload: unknown = null;
  try {
    payload = await response.json();
  } catch {
    // Non-JSON error body; fall back to status text.
  }
  const envelope =
    payload !== null && typeof payload === 'object'
      ? (payload as Record<string, unknown>)
      : {};
  const code = typeof envelope.code === 'string' ? envelope.code : 'UNKNOWN';
  const message =
    typeof envelope.message === 'string' ? envelope.message : response.statusText;
  return new ApiError(response.status, code, message, envelope.details);
}

function requestHeaders(init: RequestInit, extra?: Headers): Headers {
  const headers = new Headers(init.headers);
  if (extra) {
    for (const [name, value] of extra.entries()) {
      headers.set(name, value);
    }
  }
  headers.set('Accept', 'application/json');
  if (init.body !== undefined && init.body !== null && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }
  headers.set('X-Relay-Perspective', getPerspective());
  return headers;
}

async function send(path: string, init: RequestInit): Promise<Response> {
  return fetch(path, { ...init, credentials: 'same-origin' });
}

/**
 * Session loss: 401 SESSION_EXPIRED anywhere, or 404 NOT_FOUND on a read (no
 * or malformed cookie). Only the first loss of a session era is reported, so
 * concurrent failures trigger a single re-initialisation.
 */
let sessionEra = 0;
let sessionLostHandler: (() => void) | undefined;

export function onSessionLost(handler: (() => void) | undefined): void {
  sessionLostHandler = handler;
}

/** Called once a fresh session exists; responses of the old session no longer report loss. */
export function startNewSessionEra(): void {
  sessionEra += 1;
}

function isSessionLoss(error: ApiError, method: string | undefined): boolean {
  if (error.status === 401 && error.code === 'SESSION_EXPIRED') return true;
  return error.status === 404 && error.code === 'NOT_FOUND' && (method ?? 'GET') === 'GET';
}

/**
 * Single shared response validation for reads and mutations alike: any
 * non-2xx response rejects with the typed `ApiError` carrying status, code,
 * message, and details, so mutation success paths never run for 400/403/409/500
 * responses, and business declines surface as errors rather than being
 * retried. Session loss is also reported to the registered handler.
 */
async function sendValidated(path: string, init: RequestInit): Promise<Response> {
  const era = sessionEra;
  const response = await send(path, init);
  if (response.ok) return response;
  const error = await toApiError(response);
  if (era === sessionEra && path !== '/api/session' && isSessionLoss(error, init.method)) {
    sessionLostHandler?.();
  }
  throw error;
}

/**
 * Fetch wrapper for Relay's single-origin API. Always sends the perspective
 * header, defaults to JSON content handling, and rejects non-2xx responses
 * with a typed `ApiError` tolerant of the `{ code, message, details }`
 * envelope (or of bodies that do not match it).
 */
export async function apiFetch(path: string, init: RequestInit = {}): Promise<Response> {
  return sendValidated(path, { ...init, headers: requestHeaders(init) });
}

async function readJson<T>(response: Response): Promise<T> {
  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}

/** GET-style JSON call with the perspective header attached. */
export async function apiGet<T>(path: string): Promise<T> {
  return readJson<T>(await apiFetch(path));
}

/**
 * Attach the mutation's captured workspace generation to the request body,
 * merging into a JSON body when one is supplied.
 */
function withGeneration(body: unknown, generation: number): string {
  let parsed: Record<string, unknown> = {};
  if (typeof body === 'string' && body.trim().length > 0) {
    try {
      const value: unknown = JSON.parse(body);
      parsed = value !== null && typeof value === 'object'
        ? (value as Record<string, unknown>)
        : {};
    } catch {
      parsed = {};
    }
  } else if (body !== null && typeof body === 'object') {
    parsed = body as Record<string, unknown>;
  }
  return JSON.stringify({ ...parsed, generation });
}

/**
 * Mutating JSON call bound to one operation identity.
 *
 * The caller supplies a `MutationContext` (see `mutationContextFromWorkspace`)
 * created when the user initiated the action; the context's action id drives
 * the shared in-flight lifecycle in `lib/operationKeys.ts`, so double-clicks
 * join the running attempt sequence and manual retries of an unresolved
 * action reuse the original key. Each attempt sends the context's
 * `Idempotency-Key` header and generation field.
 *
 * Retries happen only for genuine transport failures (fetch rejections and
 * network errors) and are bounded; HTTP responses — success or business
 * decline — are definitive outcomes and are never retried. An exhausted
 * transport sequence leaves the action unresolved with its key pinned, so
 * the server's idempotency replay, not a fresh execution, absorbs the next
 * attempt of that same action.
 */
export async function apiMutate<T>(
  context: MutationContext,
  path: string,
  init: RequestInit = {},
): Promise<T> {
  return executeMutation(context, async (bound): Promise<T> => {
    const headers = requestHeaders(init, new Headers({
      'Idempotency-Key': bound.operationKey,
    }));
    const mutatingInit: RequestInit = {
      ...init,
      method: init.method ?? 'POST',
      headers,
      body: withGeneration(init.body, bound.generation),
    };
    let lastTransportFailure: unknown = undefined;
    for (let attempt = 0; attempt <= TRANSPORT_RETRIES; attempt += 1) {
      try {
        return await readJson<T>(await sendValidated(path, mutatingInit));
      } catch (error) {
        if (error instanceof ApiError) {
          // Definitive business outcome (including declines): settles as-is.
          throw error;
        }
        lastTransportFailure = error;
      }
    }
    throw new TransportError(
      `Relay request to ${path} failed after ${TRANSPORT_RETRIES + 1} transport attempts`,
      lastTransportFailure,
    );
  });
}
