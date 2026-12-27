import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { ApiError, apiMutate } from './api';
import { TransportError, mutationContextFor } from './operationKeys';

/**
 * Regression tests for the Task 1.2 API-client review findings, using a
 * manually controlled global fetch stub in the node environment (no DOM).
 */

interface RecordedCall {
  readonly url: string;
  readonly init: RequestInit;
}

let calls: RecordedCall[];
let outcomes: Array<() => Promise<Response>>;
const realFetch = globalThis.fetch;

beforeEach(() => {
  calls = [];
  outcomes = [];
  globalThis.fetch = vi.fn(
    async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
      calls.push({ url: String(input), init: init ?? {} });
      const next = outcomes.shift();
      if (next === undefined) {
        throw new TypeError('unexpected extra fetch call');
      }
      return next();
    },
  );
});

afterEach(() => {
  globalThis.fetch = realFetch;
  vi.restoreAllMocks();
});

function enqueueResponse(status: number, body?: unknown): void {
  outcomes.push(async () =>
    new Response(body === undefined ? null : JSON.stringify(body), {
      status,
      headers: { 'content-type': 'application/json' },
    }),
  );
}

function enqueueTransportFailure(message = 'network down'): void {
  outcomes.push(async () => {
    throw new TypeError(message);
  });
}

function headerOf(call: RecordedCall, name: string): string | null {
  return new Headers(call.init.headers).get(name);
}

function bodyOf(call: RecordedCall): Record<string, unknown> {
  return JSON.parse(String(call.init.body)) as Record<string, unknown>;
}

describe('H1 mutation HTTP error handling shares read validation', () => {
  it('rejects with ApiError carrying status and code for a 400 validation decline', async () => {
    const context = mutationContextFor('h1-400', 1);
    enqueueResponse(400, {
      code: 'VALIDATION',
      message: 'amount must be positive',
      details: { field: 'amount' },
    });
    const onSuccess = vi.fn();
    await expect(apiMutate(context, '/api/payments')).rejects.toSatisfy(
      (error: unknown) =>
        error instanceof ApiError &&
        error.status === 400 &&
        error.code === 'VALIDATION' &&
        error.message === 'amount must be positive' &&
        (error as ApiError).details !== undefined,
    );
    expect(onSuccess).not.toHaveBeenCalled();
    expect(calls).toHaveLength(1);
  });

  it('rejects with ApiError for a 403 role decline without retrying', async () => {
    enqueueResponse(403, { code: 'FORBIDDEN_ROLE', message: 'Approver only' });
    await expect(
      apiMutate(mutationContextFor('h1-403', 1), '/api/payments/42/review'),
    ).rejects.toSatisfy(
      (error: unknown) =>
        error instanceof ApiError && error.status === 403 && error.code === 'FORBIDDEN_ROLE',
    );
    expect(calls).toHaveLength(1);
  });

  it('rejects with ApiError for a 409 business decline without retrying', async () => {
    enqueueResponse(409, { code: 'STALE_REVISION', message: 'revision is stale' });
    await expect(
      apiMutate(mutationContextFor('h1-409', 1), '/api/payments/42/review'),
    ).rejects.toSatisfy(
      (error: unknown) =>
        error instanceof ApiError && error.status === 409 && error.code === 'STALE_REVISION',
    );
    expect(calls).toHaveLength(1);
  });

  it('rejects with ApiError for a 500 response with a JSON body', async () => {
    enqueueResponse(500, { code: 'INTERNAL', message: 'boom' });
    await expect(
      apiMutate(mutationContextFor('h1-500', 1), '/api/payments/42/withdraw'),
    ).rejects.toSatisfy(
      (error: unknown) =>
        error instanceof ApiError && error.status === 500 && error.code === 'INTERNAL',
    );
    expect(calls).toHaveLength(1);
  });

  it('resolves a 2xx response with the parsed body and perspective header', async () => {
    enqueueResponse(200, { id: 42, status: 'PENDING_APPROVAL' });
    const body = await apiMutate(
      mutationContextFor('h1-200', 1),
      '/api/payments',
      { body: JSON.stringify({ amount: '50.00' }) },
    );
    expect(body).toEqual({ id: 42, status: 'PENDING_APPROVAL' });
    expect(calls).toHaveLength(1);
    // New tabs default to the Approver perspective (Requirement 4.7).
    expect(headerOf(calls[0], 'X-Relay-Perspective')).toBe('APPROVER');
    expect(calls[0].init.method).toBe('POST');
  });
});

describe('H2 unresolved transport failures keep the original operation key pinned', () => {
  it('exhausts bounded retries, then reuses the ORIGINAL key on the next invocation of the same actionId', async () => {
    const actionId = 'h2-unresolved';
    const first = mutationContextFor(actionId, 4);
    enqueueTransportFailure();
    enqueueTransportFailure();
    enqueueTransportFailure();
    await expect(apiMutate(first, '/api/payments')).rejects.toBeInstanceOf(TransportError);
    expect(calls).toHaveLength(3);
    const attemptKeys = calls.map((call) => headerOf(call, 'Idempotency-Key'));
    expect(new Set(attemptKeys).size).toBe(1);

    const retryContext = mutationContextFor(actionId, 9);
    expect(retryContext.operationKey).toBe(attemptKeys[0]);
    expect(retryContext.generation).toBe(4);
    enqueueResponse(200, { ok: true });
    const body = await apiMutate(retryContext, '/api/payments');
    expect(body).toEqual({ ok: true });
    expect(calls).toHaveLength(4);
    expect(headerOf(calls[3], 'Idempotency-Key')).toBe(attemptKeys[0]);
    expect(bodyOf(calls[3]).generation).toBe(4);
  });

  it('retries transport failures under the same key and then succeeds', async () => {
    enqueueTransportFailure();
    enqueueTransportFailure();
    enqueueResponse(200, { id: 7 });
    const body = await apiMutate(mutationContextFor('h2-retry', 2), '/api/payments');
    expect(body).toEqual({ id: 7 });
    expect(calls).toHaveLength(3);
    const keys = new Set(calls.map((call) => headerOf(call, 'Idempotency-Key')));
    expect(keys.size).toBe(1);
  });

  it('releases the key after a definitive 409 decline so a new invocation gets a fresh key', async () => {
    const actionId = 'h2-release';
    enqueueResponse(409, { code: 'INSUFFICIENT_FUNDS', message: 'shortfall' });
    await expect(apiMutate(mutationContextFor(actionId, 2), '/api/payments/1/review')).rejects
      .toBeInstanceOf(ApiError);
    const releasedKey = headerOf(calls[0], 'Idempotency-Key');

    const later = mutationContextFor(actionId, 2);
    expect(later.operationKey).not.toBe(releasedKey);
    enqueueResponse(200, { ok: true });
    await apiMutate(later, '/api/payments/1/review');
    expect(calls).toHaveLength(2);
    expect(headerOf(calls[1], 'Idempotency-Key')).toBe(later.operationKey);
  });
});

describe('H3 concurrent invocations of one actionId join one attempt sequence', () => {
  it('shares one network attempt and result between racing double-clicks', async () => {
    const actionId = 'h3-join';
    let resolveFetch!: (response: Response) => void;
    outcomes.push(
      () =>
        new Promise<Response>((resolve) => {
          resolveFetch = resolve;
        }),
    );
    const first = mutationContextFor(actionId, 3);
    const second = mutationContextFor(actionId, 3);
    const firstCall = apiMutate(first, '/api/payments', { body: '{"amount":"1.00"}' });
    const secondCall = apiMutate(second, '/api/payments', { body: '{"amount":"1.00"}' });
    resolveFetch(new Response(JSON.stringify({ joined: true }), { status: 200 }));
    const [firstBody, secondBody] = await Promise.all([firstCall, secondCall]);
    expect(firstBody).toEqual({ joined: true });
    expect(secondBody).toEqual(firstBody);
    expect(calls).toHaveLength(1);

    enqueueResponse(200, { fresh: true });
    const laterContext = mutationContextFor(actionId, 3);
    expect(laterContext.operationKey).not.toBe(headerOf(calls[0], 'Idempotency-Key'));
    await apiMutate(laterContext, '/api/payments');
    expect(calls).toHaveLength(2);
  });

  it('joins concurrent callers onto one bounded transport sequence without doubling attempts', async () => {
    const actionId = 'h3-transport';
    enqueueTransportFailure();
    enqueueTransportFailure();
    enqueueTransportFailure();
    const context = mutationContextFor(actionId, 3);
    const first = apiMutate(context, '/api/payments');
    const second = apiMutate(mutationContextFor(actionId, 3), '/api/payments');
    await expect(Promise.allSettled([first, second])).resolves.toSatisfy(
      (results: PromiseSettledResult<unknown>[]) =>
        results.every((result) => result.status === 'rejected'),
    );
    expect(calls).toHaveLength(3);
  });
});

describe('M3 retries preserve operationKey and generation captured at action creation', () => {
  it('sends the same Idempotency-Key and generation on every attempt', async () => {
    enqueueTransportFailure();
    enqueueResponse(200, { id: 1 });
    const body = await apiMutate(
      mutationContextFor('m3-generation', 7),
      '/api/payments',
      { body: JSON.stringify({ amount: '50.00', rail: 'WIRE' }) },
    );
    expect(body).toEqual({ id: 1 });
    expect(calls).toHaveLength(2);
    const operationKey = headerOf(calls[0], 'Idempotency-Key');
    for (const call of calls) {
      expect(headerOf(call, 'Idempotency-Key')).toBe(operationKey);
      const sentBody = bodyOf(call);
      expect(sentBody.generation).toBe(7);
      expect(sentBody.amount).toBe('50.00');
      expect(sentBody.rail).toBe('WIRE');
    }
  });

  it('refuses to build a context without a loaded generation', () => {
    expect(() => mutationContextFor('m3-null-generation', null as unknown as number)).toThrow(TypeError);
  });
});
