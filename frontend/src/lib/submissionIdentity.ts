import {
  isActionUnresolved,
  mutationContextFor,
  newOperationKey,
  type MutationContext,
} from './operationKeys';

/**
 * Operation identity for one user-initiated submission (Requirements 2.7-2.9).
 *
 * A form or dialog creates one `MutationContext` when it opens. Every
 * transmission of that same submission (the first press, "Submit anyway", a
 * transport retry, an unresolved retry) goes through `contextFor`:
 * - an unresolved (transport-failed) submission keeps its pinned original key;
 * - the same content reuses the same key;
 * - if the content changed after a request was already sent and settled, the
 *   key is renewed so the server does not see one key with two bodies.
 * A deliberately new form or dialog builds a new `OperationIdentity` from a
 * fresh `createMutationContext`.
 */
export class OperationIdentity {
  private context: MutationContext;
  private sentSignature: string | null = null;

  constructor(initial: MutationContext) {
    this.context = initial;
  }

  get actionId(): string {
    return this.context.actionId;
  }

  contextFor(signature: string): MutationContext {
    if (isActionUnresolved(this.context.actionId)) {
      return mutationContextFor(this.context.actionId, this.context.generation);
    }
    if (this.sentSignature !== null && this.sentSignature !== signature) {
      this.context = { ...this.context, operationKey: newOperationKey() };
    }
    this.sentSignature = signature;
    return this.context;
  }
}
