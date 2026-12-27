import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
  useSyncExternalStore,
} from 'react';
import { useSearchParams } from 'react-router-dom';
import { ActionDialog } from '@/components/ActionDialog';
import { ApproveDialog } from '@/components/ApproveDialog';
import { DemoDialog, scenarioNoteName } from '@/components/DemoDialog';
import { GuideDialog } from '@/components/GuideDialog';
import { Header } from '@/components/Header';
import { Modal } from '@/components/Modal';
import { PaymentDetail, type DetailAction } from '@/components/PaymentDetail';
import { PaymentForm } from '@/components/PaymentForm';
import { PaymentList } from '@/components/PaymentList';
import { FundingBanner, SummaryStrip } from '@/components/SummaryStrip';
import { apiGet, onSessionLost, startNewSessionEra } from '@/lib/api';
import { RESET_ELSEWHERE_MESSAGE, STALE_MESSAGE, friendlyMessage } from '@/lib/errors';
import {
  decideSelection,
  noticeFromDialog,
  declineMessage,
  staleMessage,
  type StaleCode,
  type StaleNotice,
} from '@/lib/stale';
import { hasMoreToRight } from '@/lib/tabHint';
import { formatDate, formatMoney, statusLabel } from '@/lib/format';
import { clearUnresolvedActions, createMutationContext } from '@/lib/operationKeys';
import { fetchWorkspace, processingTransitions, transitionMessage } from '@/lib/payments';
import { usePerspective, type Perspective } from '@/lib/perspective';
import { workspaceQueryKey } from '@/lib/queryClient';
import type {
  OutcomeMode,
  Payment,
  PaymentResult,
  PaymentStatus,
  Workspace as WorkspaceData,
} from '@/lib/types';
import { initialUiState, uiReducer, type UiState } from '@/lib/uiState';
import {
  TAB_LABELS,
  defaultTab,
  parseViewState,
  serializeViewState,
  tabCount,
  tabsFor,
  toApiFilters,
  viewForTab,
  type DueFilter,
  type TabId,
  type ViewState,
} from '@/lib/viewState';
import {
  broadcastWorkspaceInvalidated,
  subscribeToWorkspaceInvalidation,
} from '@/lib/workspaceChannel';

/** Workspace refetch cadence while any payment is processing. */
const PROCESSING_POLL_MS = 1500;
const EXPIRY_NOTICE =
  'Your previous demo session expired after 24 hours of inactivity. A fresh workspace has been started.';
const NARROW_QUERY = '(max-width: 950px)';
const INTRO_KEY = 'relay.introSeen';
const SCROLL_KEY = 'relayScrollY';

function subscribeNarrow(listener: () => void): () => void {
  const media = window.matchMedia(NARROW_QUERY);
  media.addEventListener('change', listener);
  return () => media.removeEventListener('change', listener);
}

function useNarrow(): boolean {
  return useSyncExternalStore(
    subscribeNarrow,
    () => window.matchMedia(NARROW_QUERY).matches,
    () => false,
  );
}

function introSeen(): boolean {
  try {
    return window.localStorage.getItem(INTRO_KEY) === '1';
  } catch {
    return false;
  }
}

function markIntroSeen(): void {
  try {
    window.localStorage.setItem(INTRO_KEY, '1');
  } catch {
    // Storage unavailable: the intro may show again next visit.
  }
}

/**
 * Sarah's landing (I22): on entering the Preparer perspective she starts on Changes
 * requested when corrections exist. The per-tab flag records that the landing ran or
 * that she navigated herself, so refreshes and reloads keep her choice.
 */
const LANDING_KEY = 'relay.preparerLanded';

function preparerLanded(): boolean {
  try {
    return window.sessionStorage.getItem(LANDING_KEY) === '1';
  } catch {
    return false;
  }
}

function setPreparerLanded(value: boolean): void {
  try {
    if (value) window.sessionStorage.setItem(LANDING_KEY, '1');
    else window.sessionStorage.removeItem(LANDING_KEY);
  } catch {
    // Storage unavailable: the landing may run again on reload.
  }
}

interface SessionInfo {
  generation: number;
  sessionExpired: boolean;
}

/**
 * Single GET /api/session before any other request (Requirement 11.25). Not
 * refetched on its own: a lost session is re-initialised by `recoverSession`.
 */
function useSession() {
  return useQuery({
    queryKey: ['session'],
    queryFn: () => apiGet<SessionInfo>('/api/session'),
    staleTime: Infinity,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    retry: 1,
  });
}

export default function WorkspaceRoute() {
  const session = useSession();
  const [perspective, setPerspective] = usePerspective();
  if (session.isPending || session.isError) {
    return (
      <>
        <Header perspective={perspective} onSwitch={setPerspective} onGuide={() => undefined} />
        <main>
          <div className="card">
            {session.isError ? (
              <div className="empty" role="alert">
                <h2>Couldn’t start your session</h2>
                <p>{friendlyMessage(session.error)}</p>
                <button type="button" className="primary" onClick={() => void session.refetch()}>
                  Try again
                </button>
              </div>
            ) : (
              <div className="empty" role="status">
                <h2>Loading…</h2>
              </div>
            )}
          </div>
        </main>
      </>
    );
  }
  return <WorkspaceApp />;
}

function initUi(): UiState {
  return introSeen() ? initialUiState : { ...initialUiState, dialog: { kind: 'guide' } };
}

function WorkspaceApp() {
  const session = useSession();
  const [expiryDismissed, setExpiryDismissed] = useState(false);
  const queryClient = useQueryClient();
  const [perspective, setPerspective] = usePerspective();
  const [searchParams, setSearchParams] = useSearchParams();
  const [ui, dispatch] = useReducer(uiReducer, undefined, initUi);
  const [toast, setToast] = useState('');
  const toastTimer = useRef<number | undefined>(undefined);
  const narrow = useNarrow();
  const [notice, setNotice] = useState<StaleNotice | null>(null);
  const [declined, setDeclined] = useState<{
    paymentId: number;
    vendorName: string;
    shortfall: string;
  } | null>(null);
  const [currentStatus, setCurrentStatus] = useState<string | undefined>(undefined);
  const tabsRef = useRef<HTMLElement>(null);
  const [moreTabs, setMoreTabs] = useState(false);
  const panelRef = useRef<HTMLDivElement>(null);
  const pendingScroll = useRef<number | null>(null);
  // Action epoch: role switches, resets, and session recovery advance the counter, so a
  // mutation that settles afterwards can tell it belongs to a view that no longer exists.
  const epochRef = useRef(0);
  const perspectiveRef = useRef(perspective);
  perspectiveRef.current = perspective;
  const generationRef = useRef<number | undefined>(undefined);
  const recovery = useRef<Promise<void> | null>(null);

  const view = useMemo(
    () => parseViewState(searchParams.toString(), perspective),
    [searchParams, perspective],
  );
  const filters = useMemo(() => toApiFilters(view), [view]);
  const statusKey = JSON.stringify(filters.status ?? []);

  const query = useQuery({
    queryKey: workspaceQueryKey(perspective, filters),
    queryFn: () => fetchWorkspace(filters),
    // Light polling only while a payment is processing; focus refetch and cross-tab signals stay on.
    refetchInterval: (q) => ((q.state.data?.statusCounts?.PROCESSING ?? 0) > 0 ? PROCESSING_POLL_MS : false),
    // Keep rows while typing a search; never carry data across perspectives or tabs.
    placeholderData: (previous, previousQuery) => {
      const key = previousQuery?.queryKey;
      return key !== undefined &&
        key[1] === perspective &&
        JSON.stringify(key[2].status ?? []) === statusKey
        ? previous
        : undefined;
    },
  });
  const loaded = query.data !== undefined && query.data.perspective === perspective ? query.data : undefined;
  // While Sarah's landing is undecided, show the loading state rather than a view that may
  // be replaced a moment later.
  const [landing, setLanding] = useState(
    () => perspective === 'PREPARER' && searchParams.toString() === '' && !preparerLanded(),
  );
  // When the current entry began: the landing decides only from a request completed after it.
  const landingSince = useRef(Date.now());
  const landingPending = landing && perspective === 'PREPARER';
  // Rows render in the server's order, verbatim, for every perspective and sort.
  const workspace: WorkspaceData | undefined = landingPending ? undefined : loaded;

  // Decide Sarah's landing once per entry, from the first settled workspace's counts.
  useEffect(() => {
    if (!landing) return;
    if (perspective !== 'PREPARER') {
      setLanding(false);
      return;
    }
    // Wait for a settled request; an error waits for the user's retry rather than looping.
    if (loaded === undefined || query.isPlaceholderData || query.isFetching || query.isError) return;
    // Cached data from before this entry may be stale: decide only from a fresh response.
    if (query.dataUpdatedAt < landingSince.current) {
      void query.refetch();
      return;
    }
    setPreparerLanded(true);
    setLanding(false);
    if ((loaded.statusCounts.CHANGES_REQUESTED ?? 0) > 0) {
      // Desktop then selects the first correction by the server's priority order.
      dispatch({ type: 'select', paymentId: null });
      // The landing shows every correction: default filters and priority order.
      setSearchParams(serializeViewState(viewForTab('changes'), 'PREPARER'), { replace: true });
    }
  }, [landing, perspective, loaded, query, setSearchParams]);

  generationRef.current = workspace?.sessionGeneration;

  /**
   * Whether the view that started an action is still the one on screen. Callbacks
   * handed to dialogs close over this render's epoch and perspective (and the
   * generation the action captured), so they stay bound to the action's origin.
   */
  const bornEpoch = epochRef.current;
  const bornGeneration = ui.dialog !== null && 'context' in ui.dialog ? ui.dialog.context.generation : undefined;
  const actionIsCurrent = (checkGeneration = true): boolean =>
    epochRef.current === bornEpoch &&
    perspectiveRef.current === perspective &&
    (!checkGeneration || bornGeneration === undefined || generationRef.current === bornGeneration);

  const showToast = useCallback((message: string) => {
    window.clearTimeout(toastTimer.current);
    setToast(message);
    toastTimer.current = window.setTimeout(() => setToast(''), 3200);
  }, []);

  // Cross-tab sync: refetch this tab's own perspective-scoped query on signal.
  useEffect(
    () =>
      subscribeToWorkspaceInvalidation(() => {
        void queryClient.invalidateQueries({ queryKey: ['workspace', perspective] });
      }),
    [queryClient, perspective],
  );

  // Session lost (401 SESSION_EXPIRED / missing cookie): start a fresh session once, drop
  // everything tied to the old one, and show the expiry notice.
  const recoverSession = useCallback((): Promise<void> => {
    if (recovery.current !== null) return recovery.current;
    const flight = (async () => {
      try {
        const info = await apiGet<SessionInfo>('/api/session');
        startNewSessionEra();
        epochRef.current += 1;
        clearUnresolvedActions();
        window.clearTimeout(toastTimer.current);
        setToast('');
        setNotice(null);
        setDeclined(null);
        setCurrentStatus(undefined);
        setExpiryDismissed(false);
        processingSeen.current = new Map();
        dispatch({ type: 'switchPerspective' });
        await queryClient.cancelQueries();
        queryClient.setQueryData(['session'], info);
        await queryClient.resetQueries({ predicate: (q) => q.queryKey[0] !== 'session' });
      } catch {
        // The next failing request will try again.
      } finally {
        recovery.current = null;
      }
    })();
    recovery.current = flight;
    return flight;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [queryClient]);
  useEffect(() => {
    onSessionLost(() => void recoverSession());
    return () => onSessionLost(undefined);
  }, [recoverSession]);

  // A payment that leaves PROCESSING while visible: announce it once.
  const processingSeen = useRef(new Map<number, { status: PaymentStatus; vendorName: string }>());
  const fetchToken = useRef(0);
  useEffect(() => {
    if (workspace === undefined) return;
    fetchToken.current += 1;
    const bornEpochHere = epochRef.current;
    const bornGenerationHere = workspace.sessionGeneration;
    const announce = (vendorName: string, status: PaymentStatus) => {
      // Results fetched under a previous perspective, reset, or session never toast.
      if (
        epochRef.current !== bornEpochHere ||
        perspectiveRef.current !== perspective ||
        generationRef.current !== bornGenerationHere
      ) {
        return;
      }
      const message = transitionMessage(vendorName, status);
      if (message !== null) showToast(message);
    };
    const now = new Map(workspace.payments.map((p) => [p.paymentId, p.status] as const));
    const moved = processingTransitions(processingSeen.current, now);
    processingSeen.current = new Map(
      workspace.payments
        .filter((p) => p.status === 'PROCESSING')
        .map((p) => [p.paymentId, { status: p.status, vendorName: p.vendorName }] as const),
    );
    for (const m of moved) if (m.status !== undefined) announce(m.vendorName, m.status);
    const unlisted = moved.filter((m) => m.status === undefined);
    const hidden = (workspace.statusCounts.PROCESSING ?? 0) > processingSeen.current.size;
    if (unlisted.length === 0 && !hidden) return;
    // Processing payments outside this view's filters: the unfiltered list tells what became of them.
    const token = ++fetchToken.current;
    void queryClient
      .fetchQuery({
        queryKey: workspaceQueryKey(perspective, {}),
        queryFn: () => fetchWorkspace({}),
        staleTime: 0,
      })
      .then((all) => {
        for (const m of unlisted) {
          const p = all.payments.find((x) => x.paymentId === m.paymentId);
          if (p !== undefined && p.status !== 'PROCESSING') announce(p.vendorName, p.status);
        }
        if (token !== fetchToken.current) return; // a newer workspace superseded this snapshot
        for (const p of all.payments) {
          if (p.status === 'PROCESSING') {
            processingSeen.current.set(p.paymentId, { status: p.status, vendorName: p.vendorName });
          }
        }
      })
      .catch(() => undefined);
  }, [workspace, perspective, queryClient, showToast]);

  // List scroll position: remembered in history.state (survives refresh) and restored after loads.
  useEffect(() => {
    let timer: number | undefined;
    const onScroll = () => {
      window.clearTimeout(timer);
      timer = window.setTimeout(() => {
        try {
          window.history.replaceState({ ...(window.history.state ?? {}), [SCROLL_KEY]: window.scrollY }, '');
        } catch {
          // History state unavailable; scroll restoration is best effort.
        }
      }, 120);
    };
    window.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener('scroll', onScroll);
    };
  }, []);

  const restored = useRef(false);
  useLayoutEffect(() => {
    if (workspace === undefined) return;
    if (pendingScroll.current !== null) {
      window.scrollTo(0, pendingScroll.current);
      pendingScroll.current = null;
      restored.current = true;
    } else if (!restored.current) {
      restored.current = true;
      const saved = (window.history.state as Record<string, unknown> | null)?.[SCROLL_KEY];
      if (typeof saved === 'number' && saved > 0) window.scrollTo(0, saved);
    }
  }, [workspace]);

  const payments = workspace?.payments;
  const selected: Payment | undefined = useMemo(() => {
    if (payments === undefined) return undefined;
    const found = payments.find((p) => p.paymentId === ui.selectedId);
    return found ?? (narrow ? undefined : payments[0]);
  }, [payments, ui.selectedId, narrow]);

  useEffect(() => {
    if (panelRef.current !== null) panelRef.current.scrollTop = 0;
  }, [selected?.paymentId]);

  // The drawer only exists for a payment in the settled list; while a refetch
  // is bringing in a just-submitted payment, keep the drawer request open.
  const settledList = !query.isFetching && !query.isPlaceholderData;
  useEffect(() => {
    if (
      ui.drawerOpen &&
      settledList &&
      payments !== undefined &&
      !payments.some((p) => p.paymentId === ui.selectedId)
    ) {
      dispatch({ type: 'closeDrawer' });
    }
  }, [ui.drawerOpen, ui.selectedId, payments, settledList]);

  // After a refused action: keep the selection while the payment is still listed, else release it.
  useEffect(() => {
    if (notice === null || !settledList || payments === undefined) return;
    const ids = payments.map((p) => p.paymentId);
    if (decideSelection(ui.selectedId, notice.paymentId, ids) === 'release') {
      dispatch({ type: 'select', paymentId: null });
    }
  }, [notice, settledList, payments, ui.selectedId]);
  // Mobile tab strip: fade at the right edge while more tabs are scrolled out of view.
  useEffect(() => {
    const strip = tabsRef.current;
    if (strip === null) return undefined;
    const update = () =>
      setMoreTabs(hasMoreToRight(strip.scrollLeft, strip.clientWidth, strip.scrollWidth));
    update();
    strip.addEventListener('scroll', update, { passive: true });
    window.addEventListener('resize', update);
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(update);
    observer?.observe(strip);
    return () => {
      strip.removeEventListener('scroll', update);
      window.removeEventListener('resize', update);
      observer?.disconnect();
    };
  }, [perspective, workspace === undefined]);
  function setView(next: ViewState, replace = false) {
    // Sarah's own navigation (or an action's follow-up view) replaces the landing, including
    // one still waiting for its workspace response.
    if (perspective === 'PREPARER') {
      setPreparerLanded(true);
      setLanding(false);
    }
    setSearchParams(serializeViewState(next, perspective), { replace });
  }

  function navigate(tab: TabId, due: DueFilter = '') {
    dispatch({ type: 'select', paymentId: null });
    setView(viewForTab(tab, due));
  }

  function switchTo(next: Perspective) {
    if (next === perspective) return;
    epochRef.current += 1;
    pendingScroll.current = window.scrollY;
    window.clearTimeout(toastTimer.current);
    setToast('');
    setNotice(null);
    setDeclined(null);
    processingSeen.current = new Map();
    dispatch({ type: 'switchPerspective' });
    // Entering Sarah's perspective lands her again; leaving it cancels any pending landing.
    setPreparerLanded(false);
    landingSince.current = Date.now();
    setLanding(next === 'PREPARER');
    setPerspective(next);
    // Keep search, method, due, and sort; the tab returns to the new role's default.
    setSearchParams(serializeViewState({ ...view, tab: defaultTab(next) }, next));
  }

  function closeGuide() {
    markIntroSeen();
    dispatch({ type: 'closeDialog' });
  }

  function startAs(next: Perspective) {
    closeGuide();
    switchTo(next);
  }

  // Actions need the loaded workspace's generation; none is offered before it exists.
  const generation = workspace?.sessionGeneration;

  function onAction(action: DetailAction, payment: Payment) {
    if (generation === undefined) return;
    const base = {
      paymentId: payment.paymentId,
      revisionId: payment.currentRevisionId,
      revisionNumber: payment.revisionNumber,
      vendorName: payment.vendorName,
      invoiceNumber: payment.invoiceNumber,
      rail: payment.rail,
      totalCommitment: payment.totalCommitment,
      context: createMutationContext(generation),
    };
    if (action === 'EDIT') {
      dispatch({
        type: 'openDialog',
        dialog: {
          kind: 'form',
          paymentId: payment.paymentId,
          baseRevisionId: payment.currentRevisionId,
          payment,
          context: base.context,
        },
      });
    } else if (action === 'APPROVE') {
      dispatch({
        type: 'openDialog',
        dialog: {
          kind: 'approve',
          ...base,
          amount: payment.amount,
          fee: payment.fee,
          projectedAvailableBalance: payment.projectedAvailableBalance ?? 0,
        },
      });
    } else if (action === 'VERIFY') {
      dispatch({ type: 'openDialog', dialog: { kind: 'verify', ...base } });
    } else if (action === 'WITHDRAW') {
      dispatch({ type: 'openDialog', dialog: { kind: 'withdraw', ...base } });
    } else {
      dispatch({ type: 'openDialog', dialog: { kind: 'review', action, ...base } });
    }
  }

  function openScenarios() {
    if (generation === undefined) return;
    dispatch({ type: 'openDialog', dialog: { kind: 'demo', context: createMutationContext(generation) } });
  }

  function onDepositPosted() {
    if (workspace !== undefined) broadcastWorkspaceInvalidated(workspace.sessionGeneration);
    if (!actionIsCurrent()) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    showToast(`${formatMoney(summary?.expectedInflow.amount ?? 0)} deposit posted`);
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
  }

  function onOutcomeApplied(mode: OutcomeMode) {
    if (workspace !== undefined) broadcastWorkspaceInvalidated(workspace.sessionGeneration);
    if (!actionIsCurrent()) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    showToast(mode === 'NORMAL' ? 'Normal processing restored' : 'Scenario set for the next approval');
    dispatch({ type: 'closeDialog' });
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
  }

  function onDemoReset(newGeneration: number) {
    const current = actionIsCurrent();
    broadcastWorkspaceInvalidated(newGeneration);
    if (!current) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    epochRef.current += 1;
    processingSeen.current = new Map();
    setNotice(null);
    setDeclined(null);
    setCurrentStatus(undefined);
    dispatch({ type: 'closeDialog' });
    dispatch({ type: 'select', paymentId: null });
    setView(viewForTab(defaultTab(perspective)));
    showToast('Demo reset');
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
  }

  function onDeclined(shortfall: string) {
    if (!actionIsCurrent()) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    const d = ui.dialog;
    if (d?.kind === 'approve') {
      setDeclined({ paymentId: d.paymentId, vendorName: d.vendorName, shortfall });
      showToast(`${d.vendorName} was not approved`);
    }
    dispatch({ type: 'closeDialog' });
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
  }

  function openNewPayment() {
    if (generation === undefined) return;
    dispatch({
      type: 'openDialog',
      dialog: {
        kind: 'form',
        paymentId: null,
        baseRevisionId: null,
        payment: null,
        context: createMutationContext(generation),
      },
    });
  }

  function onSelect(paymentId: number) {
    dispatch({ type: 'select', paymentId, openDrawer: narrow });
  }

  function onSuccess(result: PaymentResult) {
    const stayInQueue =
      perspective === 'APPROVER' && view.tab === 'needs' && (workspace?.statusCounts.PENDING_APPROVAL ?? 0) > 1;
    if (workspace !== undefined) broadcastWorkspaceInvalidated(workspace.sessionGeneration);
    if (!actionIsCurrent()) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    setNotice(null);
    setDeclined(null);
    // A replay reports the payment's present state, not the stored original status.
    const present = result.replayed === true && result.current != null ? result.current : result;
    showToast(`${present.vendorName} · ${statusLabel(present.status)}`);
    dispatch({ type: 'closeDialog' });
    if (stayInQueue) {
      dispatch({ type: 'select', paymentId: null });
    } else {
      dispatch({ type: 'select', paymentId: result.paymentId, openDrawer: narrow });
      setView({ ...viewForTab('all'), sort: 'NEWEST' });
    }
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
  }

  function onStale(code: StaleCode) {
    // The generation check is skipped: a stale-workspace refusal is itself the generation signal.
    if (!actionIsCurrent(false)) {
      void queryClient.invalidateQueries({ queryKey: ['workspace'] });
      return;
    }
    const next = noticeFromDialog(
      ui.dialog,
      code,
      (id) => payments?.find((p) => p.paymentId === id)?.reference,
    );
    dispatch({ type: 'closeDialog' });
    setCurrentStatus(undefined);
    setNotice(next);
    if (next === null) showToast(code === 'STALE_WORKSPACE' ? RESET_ELSEWHERE_MESSAGE : STALE_MESSAGE);
    void queryClient.invalidateQueries({ queryKey: ['workspace'] });
    if (next !== null) {
      // Learn the payment's current status even when it left the active tab or filters.
      void queryClient
        .fetchQuery({
          queryKey: workspaceQueryKey(perspective, {}),
          queryFn: () => fetchWorkspace({}),
          staleTime: 0,
        })
        .then((all) => setCurrentStatus(all.payments.find((p) => p.paymentId === next.paymentId)?.status))
        .catch(() => undefined);
    }
  }
  const visibleNow =
    notice === null || payments === undefined || !settledList
      ? true
      : payments.some((p) => p.paymentId === notice.paymentId);
  const noticeText =
    notice === null ? '' : staleMessage(notice, { status: currentStatus, visible: visibleNow });
  const noticeBanner =
    notice === null ? null : (
      <div className="warn banner" role="alert">
        <span>{noticeText}</span>
        <button type="button" onClick={() => setNotice(null)}>
          Dismiss
        </button>
      </div>
    );
  const declineBanner =
    declined === null || perspective !== 'APPROVER' ? null : (
      <div className="warn banner" role="alert">
        <span>{declineMessage(declined.vendorName, declined.shortfall)}</span>
        <button type="button" onClick={() => setDeclined(null)}>
          Dismiss
        </button>
      </div>
    );
  const declineInDetail =
    declineBanner !== null &&
    selected?.paymentId === declined?.paymentId &&
    (!narrow || ui.drawerOpen);
  const noticeInDetail =
    notice !== null &&
    visibleNow &&
    selected?.paymentId === notice.paymentId &&
    (!narrow || ui.drawerOpen);

  const businessDate = workspace?.businessDate;
  const sarah = perspective === 'PREPARER';
  const summary = workspace?.approverSummary;
  const demoControls = !sarah && workspace?.demoControlsAvailable === true;
  const nextOutcome = summary?.nextOutcome ?? 'NORMAL';
  const dialog = ui.dialog;
  const refreshFailed = query.isError && workspace !== undefined;

  return (
    <>
      <Header
        perspective={perspective}
        onSwitch={switchTo}
        onGuide={() => dispatch({ type: 'openDialog', dialog: { kind: 'guide' } })}
        onScenarios={demoControls ? openScenarios : undefined}
      />
      <main>
        <div className="between">
          <div>
            <h1>{sarah ? 'My payments' : 'Payments'}</h1>
            <small>
              {sarah ? 'Sarah Mitchell · Accountant' : 'David Chen · Owner'}
              {businessDate !== undefined && ` · ${formatDate(businessDate, true)} PT`}
            </small>
          </div>
          <div className="flex">
            {sarah && (
              <button
                type="button"
                className="primary"
                disabled={workspace === undefined}
                onClick={openNewPayment}
              >
                ＋ New payment
              </button>
            )}
            {!sarah && summary?.expectedInflow.posted === true && <b className="green">✓ Deposit posted</b>}
          </div>
        </div>
        <SummaryStrip perspective={perspective} workspace={workspace} onNavigate={navigate} />
        {!sarah && <FundingBanner summary={summary} />}
        {demoControls && nextOutcome !== 'NORMAL' && (
          <div className="simnote">
            Demo scenario set for the next approval · {scenarioNoteName(nextOutcome)}{' '}
            <button type="button" className="link" onClick={openScenarios}>
              Change
            </button>
          </div>
        )}
        {session.data?.sessionExpired === true && !expiryDismissed && (
          <div className="warn banner" role="status">
            <span>{EXPIRY_NOTICE}</span>
            <button type="button" onClick={() => setExpiryDismissed(true)}>
              Dismiss
            </button>
          </div>
        )}
        {refreshFailed && (
          <div className="warn banner" role="alert">
            <span>Couldn’t refresh payments. Showing the last loaded data.</span>
            <button type="button" onClick={() => void query.refetch()}>
              Retry
            </button>
          </div>
        )}
        {!noticeInDetail && noticeBanner}
        {!declineInDetail && declineBanner}
        <div className={`tabs-wrap${moreTabs ? ' more' : ''}`}>
        <nav className="tabs" aria-label="Payment views" ref={tabsRef}>
          {tabsFor(perspective).map((tab) => (
            <button
              type="button"
              key={tab}
              className={view.tab === tab ? 'active' : ''}
              aria-current={view.tab === tab ? 'page' : undefined}
              onClick={() => navigate(tab)}
            >
              {TAB_LABELS[tab]} <b>{workspace ? tabCount(tab, workspace.statusCounts, workspace.totalCount) : '–'}</b>
            </button>
          ))}
        </nav>
        </div>
        <div className="grid split">
          <PaymentList
            // Remount per perspective: a pending search debounce from one role never fires in the other.
            key={perspective}
            view={view}
            workspace={workspace}
            loading={workspace === undefined && !query.isError}
            error={query.isError ? (query.error as Error) : null}
            selectedId={selected?.paymentId ?? null}
            onSelect={onSelect}
            onChange={(patch) => setView({ ...view, ...patch }, 'q' in patch)}
            onShowAll={() => navigate('all')}
            onRetry={() => void query.refetch()}
          />
          {!narrow && (
            <div className="card" id="panel" ref={panelRef}>
              {selected !== undefined && workspace !== undefined && (
                <PaymentDetail
                  key={selected.paymentId}
                  payment={selected}
                  perspective={perspective}
                  zone={workspace.businessZone}
                  availableBalance={summary?.availableBalance}
                  demoDeposit={demoControls ? summary?.expectedInflow : undefined}
                  notice={
                    <>
                      {noticeInDetail ? noticeBanner : undefined}
                      {declineInDetail ? declineBanner : undefined}
                    </>
                  }
                  onAction={(action) => onAction(action, selected)}
                />
              )}
            </div>
          )}
        </div>
        <footer>Relay · Simulated payments only</footer>
      </main>

      {narrow && ui.drawerOpen && selected !== undefined && workspace !== undefined && (
        <Modal id="drawer" label="Payment details" onClose={() => dispatch({ type: 'closeDrawer' })}>
          <PaymentDetail
            key={selected.paymentId}
            payment={selected}
            perspective={perspective}
            zone={workspace.businessZone}
            onBack={() => dispatch({ type: 'closeDrawer' })}
            availableBalance={summary?.availableBalance}
            demoDeposit={demoControls ? summary?.expectedInflow : undefined}
            notice={
              <>
                {noticeInDetail ? noticeBanner : undefined}
                {declineInDetail ? declineBanner : undefined}
              </>
            }
            onAction={(action) => onAction(action, selected)}
          />
        </Modal>
      )}

      {dialog?.kind === 'guide' && (
        <GuideDialog
          perspective={perspective}
          summary={summary}
          demoControls={demoControls}
          onClose={closeGuide} onStart={startAs}
        />
      )}
      {(dialog?.kind === 'review' ||
        dialog?.kind === 'withdraw' ||
        (dialog?.kind === 'verify' && !sarah)) && (
        <ActionDialog
          key={dialog.context.actionId}
          dialog={dialog}
          onClose={() => dispatch({ type: 'closeDialog' })}
          onSuccess={onSuccess}
          onStale={onStale}
        />
      )}
      {dialog?.kind === 'approve' && !sarah && (
        <ApproveDialog
          key={dialog.context.actionId}
          dialog={dialog}
          onClose={() => dispatch({ type: 'closeDialog' })}
          onSuccess={onSuccess}
          onDeclined={onDeclined}
          onStale={onStale}
        />
      )}
      {dialog?.kind === 'demo' && demoControls && (
        <DemoDialog
          key={dialog.context.actionId}
          dialog={dialog}
          posted={summary?.expectedInflow.posted === true}
          amount={summary?.expectedInflow.amount}
          nextOutcome={nextOutcome}
          pendingResolutions={workspace?.demo?.pendingResolutions ?? []}
          referenceOf={(id) => payments?.find((p) => p.paymentId === id)?.reference ?? `RLY-${id}`}
          onClose={() => dispatch({ type: 'closeDialog' })}
          onPosted={onDepositPosted}
          onApplied={onOutcomeApplied}
          onReset={onDemoReset}
          onStale={onStale}
        />
      )}
      {dialog?.kind === 'form' && businessDate !== undefined && workspace !== undefined && (
        <PaymentForm
          key={dialog.context.actionId}
          dialog={dialog}
          businessDate={businessDate}
          zone={workspace.businessZone}
          onClose={() => dispatch({ type: 'closeDialog' })}
          onSuccess={onSuccess}
          onStale={onStale}
        />
      )}
      <div role="status" id="toast">
        {toast}
      </div>
    </>
  );
}
