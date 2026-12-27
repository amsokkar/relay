/**
 * Operation-identity plumbing for user-initiated mutating actions
 * (Requirements 2.7, 2.8; design: idempotency by operation identity).
 *
 * One operation key is generated per user-initiated action and reused for
 * every transmission of that same action: concurrent double-clicks join the
 * single in-flight attempt sequence, and retries — automatic transport
 * retries or a later manual retry of an unresolved action — resend the
 * identical key so the server collapses them onto one operation.
 *
 * Lifecycle of a key:
 * - A definitive outcome (2xx response, or any HTTP response such as a
 *   business decline) settles the action and releases the key. A deliberate
 *   new action uses a new action id and therefore a fresh key.
 * - An action whose every attempt ended in unresolved transport failure
 *   keeps its key pinned (`unresolvedActions`): the client cannot know
 *   whether the server committed anything, so a later manual retry of that
 *   same action must reuse the ORIGINAL key and let the server replay the
 *   stored outcome instead of executing twice.
 */

/** Transport-level failure: no HTTP response resolved the action. */
export class TransportError extends Error {
  constructor(message: string, readonly cause?: unknown) {
    super(message);
    this.name = 'TransportError';
    this.cause = cause;
  }
}

/**
 * Everything a mutation needs to carry operation identity plus the workspace
 * generation captured when the user initiated the action. The generation is
 * sourced from the loaded workspace response (never null: actions are not
 * offered before a workspace has loaded) and travels with every attempt of the action, so delayed or retried
 * commands stay bound to the workspace the user acted on.
 */
export interface MutationContext {
  readonly actionId: string;
  readonly operationKey: string;
  readonly generation: number;
}

/** Minimal workspace payload shape contexts are built from. */
export interface WorkspaceSnapshot {
  readonly generation: number;
}

type InflightEntry = {
  readonly context: MutationContext;
  readonly promise: Promise<unknown>;
};

const inflightActions = new Map<string, InflightEntry>();
const unresolvedActions = new Map<string, MutationContext>();

function uuid(): string {
  const cryptoRef = globalThis.crypto;
  if (cryptoRef && typeof cryptoRef.randomUUID === 'function') {
    return cryptoRef.randomUUID();
  }
  if (cryptoRef && typeof cryptoRef.getRandomValues === 'function') {
    const bytes = cryptoRef.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('');
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 14)}`;
}

/** Generate a fresh action id for a deliberate new user action. */
export function newActionId(): string {
  return `action-${uuid()}`;
}

/** Generate a fresh operation key (UUID with a defensive fallback). */
export function newOperationKey(): string {
  return uuid();
}

/** The server requires a positive integer generation on every mutation. */
function assertGeneration(generation: number): void {
  if (!Number.isInteger(generation) || generation < 1) {
    throw new TypeError(`A mutation needs a loaded workspace generation, got ${String(generation)}`);
  }
}

/** Create a fresh context for a deliberate new user action. */
export function createMutationContext(generation: number): MutationContext {
  assertGeneration(generation);
  return {
    actionId: newActionId(),
    operationKey: newOperationKey(),
    generation,
  };
}

/**
 * Resolve the context for an action retry under a known action id. If the
 * action is unresolved-pinned, the ORIGINAL operation key and generation
 * captured at action creation are preserved, so the manual retry collapses
 * onto the server's single operation. Otherwise a fresh key is minted for
 * this action id (definitive outcomes release keys; deliberate repeats of
 * the same logical action should still use a new action id).
 */
export function mutationContextFor(
  actionId: string,
  generation: number,
): MutationContext {
  const pinned = unresolvedActions.get(actionId);
  if (pinned !== undefined) {
    return pinned;
  }
  assertGeneration(generation);
  return { actionId, operationKey: newOperationKey(), generation };
}

/**
 * Build a mutation context from a workspace payload. Product tasks call
 * this when a user initiates an action: pass the workspace snapshot so the
 * generation is captured with the action, and pass the action's stable id
 * when retrying that same action so its pinned identity is reused.
 */
export function mutationContextFromWorkspace(
  workspace: WorkspaceSnapshot,
  actionId?: string,
): MutationContext {
  return actionId === undefined
    ? createMutationContext(workspace.generation)
    : mutationContextFor(actionId, workspace.generation);
}

/** Forget pinned keys of a session that no longer exists (session recovery). */
export function clearUnresolvedActions(): void {
  unresolvedActions.clear();
}

/** Whether the given action ended unresolved and keeps its key pinned. */
export function isActionUnresolved(actionId: string): boolean {
  return unresolvedActions.has(actionId);
}

/**
 * Run one guarded mutation attempt sequence for the action.
 *
 * Concurrent invocations with the same action id join the existing promise
 * instead of racing, so one action produces exactly one network attempt
 * sequence and one key lifecycle. The owner of the in-flight entry is the
 * invocation that created it; only that owner finalizes the lifecycle on
 * settle — releasing the key on a definitive outcome (including business
 * declines) or pinning it unresolved when every attempt failed at the
 * transport level.
 */
export function executeMutation<T>(
  context: MutationContext,
  run: (context: MutationContext) => Promise<T>,
): Promise<T> {
  const existing = inflightActions.get(context.actionId);
  if (existing !== undefined) {
    return existing.promise as Promise<T>;
  }
  const attempt = run(context);
  const guarded = attempt.then(
    (value: T): T => {
      finalizeAction(context, true);
      return value;
    },
    (error: unknown): never => {
      finalizeAction(context, !(error instanceof TransportError));
      throw error;
    },
  );
  inflightActions.set(context.actionId, { context, promise: guarded });
  return guarded;
}

function finalizeAction(context: MutationContext, definitive: boolean): void {
  inflightActions.delete(context.actionId);
  if (definitive) {
    unresolvedActions.delete(context.actionId);
  } else {
    unresolvedActions.set(context.actionId, context);
  }
}
