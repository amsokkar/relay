/**
 * Cross-tab workspace invalidation signal (Requirement 4.6).
 *
 * After a successful workspace mutation, the acting tab broadcasts an
 * invalidation signal — and only that signal — on a same-origin
 * BroadcastChannel. The payload is deliberately restricted to
 * `{ type: 'workspace-invalidated', generation }`; it never carries workspace
 * or financial data. Receiving tabs invalidate their own perspective-scoped
 * query and refetch their own authorized representation.
 */

export type WorkspaceInvalidatedSignal = {
  readonly type: 'workspace-invalidated';
  readonly generation: number;
};

const CHANNEL_NAME = 'relay-workspace';

let channel: BroadcastChannel | null = null;

function acquireChannel(): BroadcastChannel | null {
  if (typeof BroadcastChannel === 'undefined') {
    // Environment without BroadcastChannel (older browsers, tests): a no-op
    // channel degrades synchronization to polling/focus refetch.
    return null;
  }
  if (channel === null) {
    try {
      channel = new BroadcastChannel(CHANNEL_NAME);
    } catch {
      return null;
    }
  }
  return channel;
}

function isSignal(data: unknown): data is WorkspaceInvalidatedSignal {
  if (data === null || typeof data !== 'object') {
    return false;
  }
  const candidate = data as { type?: unknown; generation?: unknown };
  return (
    candidate.type === 'workspace-invalidated' && typeof candidate.generation === 'number'
  );
}

/** Broadcast the invalidation signal to other tabs of this origin. */
export function broadcastWorkspaceInvalidated(generation: number): void {
  const activeChannel = acquireChannel();
  if (activeChannel === null) {
    return;
  }
  const signal: WorkspaceInvalidatedSignal = {
    type: 'workspace-invalidated',
    generation,
  };
  activeChannel.postMessage(signal);
}

/**
 * Subscribe to invalidation signals from other tabs. Returns an unsubscribe
 * function. Handlers only ever receive the typed signal, never raw payloads.
 */
export function subscribeToWorkspaceInvalidation(
  handler: (signal: WorkspaceInvalidatedSignal) => void,
): () => void {
  const activeChannel = acquireChannel();
  if (activeChannel === null) {
    return () => {
      // No channel available; nothing to unsubscribe from.
    };
  }
  const listener = (event: MessageEvent): void => {
    if (isSignal(event.data)) {
      handler(event.data);
    }
  };
  activeChannel.addEventListener('message', listener);
  return () => {
    activeChannel.removeEventListener('message', listener);
  };
}
