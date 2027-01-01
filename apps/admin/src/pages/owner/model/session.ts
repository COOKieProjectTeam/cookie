import type { QueryClient } from "@tanstack/react-query";
import {
  failureOf,
  SessionReadAfterLogoutError,
  type Failure,
  type OwnerClient,
  type Snapshot,
} from "@/shared/api";

type OnFailure = (error: Failure, invalidated: boolean) => void;
type State = {
  phase: "checking" | "ready" | "saving" | "unavailable" | "unsupported";
  snapshot: Snapshot | null;
  formKey: number;
  conflict: boolean;
  signedOut: boolean;
  failure: Failure | null;
};

// One tab, one coordinator. Only the active form ever holds enrollment data.
export function createOwnerSession(
  cache: QueryClient,
  connect: ((invalidate: () => void) => OwnerClient) | null,
) {
  let state: State = {
    phase: connect ? "checking" : "unsupported",
    snapshot: null,
    formKey: 0,
    conflict: false,
    signedOut: false,
    failure: null,
  };
  const listeners = new Set<() => void>();
  let generation = 0;
  let signals = 0;
  let writing = false;
  let closed = false;
  let hidden = false;
  const client = connect?.(invalidate);

  function update(change: Partial<State>) {
    if (closed) return;
    state = { ...state, ...change };
    listeners.forEach((listener) => listener());
  }

  function clear(resetForm: boolean) {
    generation++;
    cache.clear();
    update({ phase: "checking", formKey: state.formKey + Number(resetForm) });
  }

  function accept(next: Snapshot) {
    if (typeof next?.authenticated !== "boolean" || !next.csrfToken)
      throw new Error();
    const same =
      state.snapshot?.authenticated === next.authenticated &&
      state.snapshot.csrfToken === next.csrfToken;
    update({
      phase: "ready",
      snapshot: same ? state.snapshot : next,
      formKey: state.formKey + Number(!same),
      failure: null,
      signedOut: false,
      conflict: state.conflict && !next.authenticated,
    });
  }

  async function read() {
    if (!client || writing || closed || hidden) return;
    if (state.failure && state.failure.retryAt > Date.now()) {
      update({ phase: "unavailable" });
      return;
    }
    const turn = generation;
    try {
      const next = await client.read();
      if (closed || turn !== generation) return;
      accept(next);
    } catch (reason) {
      if (turn !== generation) return;
      const failure = failureOf(reason);
      const denied = [401, 403, 409].includes(failure.status);
      update({
        phase: "unavailable",
        failure,
        snapshot: denied ? null : state.snapshot,
      });
    }
  }

  function refresh() {
    if (closed || !client) return;
    hidden = false;
    clear(false);
    void read();
  }

  function hide(discard = false) {
    if (closed || !client) return;
    hidden = true;
    clear(discard);
  }

  function invalidate() {
    if (closed) return;
    // A previous lock holder may broadcast before our own write settles.
    // Hide immediately. Recheck the proof before showing any new setup.
    if (writing) signals++;
    clear(!writing);
    void read();
  }

  async function submit<T>(
    original: Snapshot,
    send: (api: OwnerClient) => Promise<T>,
    success: (value: T) => Snapshot | void,
    failure: OnFailure,
    logout = false,
  ) {
    const pausedLogout =
      logout &&
      original.authenticated &&
      state.phase === "unavailable" &&
      state.failure?.status === 503;
    if (
      !client ||
      closed ||
      writing ||
      (state.phase !== "ready" && !pausedLogout) ||
      state.snapshot !== original
    )
      return;
    const key = state.formKey;
    const turn = generation;
    let confirmed: Snapshot | void = undefined;
    writing = true;
    signals = 0;
    update({ phase: "saving", conflict: false });
    try {
      const value = await send(client);
      // Acknowledged logout retires the old proof and its read cooldown,
      // even when a hidden or discarded page must defer its next read.
      if (logout) update({ snapshot: null, failure: null });
      if (!closed && state.formKey === key) confirmed = success(value);
    } catch (reason) {
      if (closed) return;
      const error = failureOf(reason);
      if (reason instanceof SessionReadAfterLogoutError) {
        update({
          signedOut: true,
          snapshot: null,
          failure: error,
          formKey: state.formKey + 1,
        });
      } else if (!logout && (error.status === 409 || error.status === 403)) {
        update({ conflict: true, formKey: state.formKey + 1 });
      } else if (state.formKey === key) failure(error, signals > 0);
    } finally {
      writing = false;
      if (!closed) {
        // Login and logout already return the coordinator's verified read.
        // A further signal or visibility change needs a fresh check instead.
        if (confirmed && generation === turn + 1 && signals === 1 && !hidden)
          accept(confirmed);
        else {
          clear(false);
          if (state.signedOut) update({ phase: "unavailable" });
          else void read();
        }
      }
    }
  }

  return {
    cache,
    refresh,
    hide,
    submit,
    logout(original: Snapshot, failure: OnFailure) {
      return submit(
        original,
        (api) => api.logout(original),
        (next) => next,
        failure,
        true,
      );
    },
    getState: () => state,
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    close() {
      if (closed) return;
      closed = true;
      generation++;
      listeners.clear();
      cache.clear();
      client?.close();
    },
  };
}
export type OwnerSession = ReturnType<typeof createOwnerSession>;
