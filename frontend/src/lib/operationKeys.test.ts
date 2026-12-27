import { describe, expect, it, vi } from 'vitest';

import {
  TransportError,
  createMutationContext,
  executeMutation,
  isActionUnresolved,
  mutationContextFor,
  mutationContextFromWorkspace,
} from './operationKeys';

describe('mutation context construction', () => {
  it('createMutationContext captures fresh identities and the workspace generation', () => {
    const withGeneration = createMutationContext(12);
    const withoutGeneration = createMutationContext(13);
    expect(withGeneration.generation).toBe(12);
    expect(withoutGeneration.generation).toBe(13);
    expect(() => createMutationContext(null as unknown as number)).toThrow(TypeError);
    expect(() => createMutationContext(0)).toThrow(TypeError);
    expect(withGeneration.actionId).not.toBe(withoutGeneration.actionId);
    expect(withGeneration.operationKey).not.toBe(withoutGeneration.operationKey);
  });

  it('builds contexts from a workspace snapshot, reusing pinned identity for retries', () => {
    const workspace = { generation: 5 };
    const fresh = mutationContextFromWorkspace(workspace);
    expect(fresh.generation).toBe(5);
    const retry = mutationContextFromWorkspace(workspace, fresh.actionId);
    expect(retry.actionId).toBe(fresh.actionId);
    expect(retry.operationKey).not.toBe(fresh.operationKey);
  });
});

describe('guarded execution lifecycle', () => {
  it('pins the original context when every attempt ends unresolved', async () => {
    const actionId = 'pin-unresolved';
    const context = mutationContextFor(actionId, 4);
    const run = vi.fn(async (): Promise<never> => {
      throw new TransportError('no response');
    });
    await expect(executeMutation(context, run)).rejects.toBeInstanceOf(TransportError);
    expect(isActionUnresolved(actionId)).toBe(true);
    const pinned = mutationContextFor(actionId, 9);
    expect(pinned.operationKey).toBe(context.operationKey);
    expect(pinned.generation).toBe(4);
  });

  it('releases the pinned identity after a definitive outcome', async () => {
    const actionId = 'pin-release';
    const context = mutationContextFor(actionId, 4);
    const run = vi.fn(async (): Promise<never> => {
      throw new TransportError('no response');
    });
    await expect(executeMutation(context, run)).rejects.toBeInstanceOf(TransportError);
    expect(isActionUnresolved(actionId)).toBe(true);

    const retryContext = mutationContextFor(actionId, 4);
    const definitive = vi.fn(async (): Promise<{ ok: boolean }> => ({ ok: true }));
    await expect(executeMutation(retryContext, definitive)).resolves.toEqual({ ok: true });
    expect(isActionUnresolved(actionId)).toBe(false);
    expect(mutationContextFor(actionId, 4).operationKey).not.toBe(context.operationKey);
  });

  it('joins concurrent executions onto one guarded run', async () => {
    const actionId = 'join-one-run';
    let resolveRun!: (value: { shared: boolean }) => void;
    const run = vi.fn(
      (): Promise<{ shared: boolean }> =>
        new Promise((resolve) => {
          resolveRun = resolve;
        }),
    );
    const first = executeMutation(mutationContextFor(actionId, 1), run);
    const second = executeMutation(mutationContextFor(actionId, 1), run);
    resolveRun({ shared: true });
    const [firstValue, secondValue] = await Promise.all([first, second]);
    expect(run).toHaveBeenCalledTimes(1);
    expect(firstValue).toEqual({ shared: true });
    expect(secondValue).toEqual(firstValue);
  });
});
