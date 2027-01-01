import type { QueryClient } from "@tanstack/react-query";
import {
  createBrowserSessionClient,
  failureOf,
  SessionChangedError,
  SessionReadAfterLogoutError,
  type Failure,
  type SessionClient,
  type Snapshot,
} from "@/shared/api";

type Status =
  "checking" | "ready" | "unsupported" | "unavailable" | "signed-out";
type State = {
  status: Status;
  snapshot: Snapshot | null;
  generation: number;
  formKey: number;
  error: Failure | null;
  conflict: boolean;
};

export const initialState: State = {
  status: "checking",
  snapshot: null,
  generation: 0,
  formKey: 0,
  error: null,
  conflict: false,
};

export function createSessionStore(
  cache: QueryClient,
  connect: typeof createBrowserSessionClient | null,
) {
  let state = initialState;
  let closed = false;
  let writing = false;
  const listeners = new Set<() => void>();
  const client = connect?.(invalidate);

  function update(patch: Partial<State>) {
    if (closed) return;
    state = { ...state, ...patch };
    listeners.forEach((listener) => listener());
  }

  // Invalidate immediately, also for the tab that issued the command.
  // The form's identity only changes when its original proof is no longer valid.
  function hide() {
    update({ status: "checking", generation: state.generation + 1 });
    const filters = { queryKey: ["private"] };
    void cache.cancelQueries(filters);
    cache.removeQueries(filters);
  }

  function accept(snapshot: Snapshot) {
    const previous = state.snapshot;
    const same =
      previous &&
      previous.authenticated === snapshot.authenticated &&
      previous.csrfToken === snapshot.csrfToken;
    update({
      status: "ready",
      snapshot: same ? previous : snapshot,
      error: null,
      formKey: same ? state.formKey : state.formKey + 1,
    });
  }

  async function check() {
    if (closed || writing) return;
    if (!client) {
      update({ status: "unsupported" });
      return;
    }
    const { generation } = state;
    try {
      const current = await client.read();
      if (state.generation !== generation) return;
      if (typeof current?.authenticated !== "boolean" || !current.csrfToken)
        throw new Error();
      accept(current);
    } catch (error) {
      if (state.generation === generation)
        update({ status: "unavailable", error: failureOf(error) });
    }
  }

  function invalidate() {
    if (closed || !client) return;
    if (state.error && state.error.retryAt > Date.now()) return;
    hide();
    void check();
  }

  // The coordinator signals invalidation before settling its promise, even
  // on 202 or 401. Deliver the outcome to the original form before reconciling.
  async function execute<T>(
    original: Snapshot,
    send: () => Promise<T>,
    complete: (result: T) => Snapshot | void,
  ) {
    if (
      closed ||
      writing ||
      state.status !== "ready" ||
      state.snapshot !== original
    )
      throw new SessionChangedError();
    writing = true;
    const generation = state.generation;
    let confirmed: Snapshot | void = undefined;
    try {
      update({ conflict: false });
      const value = await send();
      confirmed = complete(value);
    } catch (error) {
      if (error instanceof SessionReadAfterLogoutError) {
        hide();
        update({
          snapshot: null,
          status: "signed-out",
          error: failureOf(error),
          formKey: state.formKey + 1,
        });
      } else {
        const { status, code } = failureOf(error);
        // A stale profile version needs fresh data, not a new session form.
        if (status === 409 && code !== "VERSION_CONFLICT")
          update({ formKey: state.formKey + 1, conflict: true });
        if (
          (status === 409 || status === 403 || !status || status >= 500) &&
          generation === state.generation
        )
          hide();
      }
      throw error;
    } finally {
      writing = false;
      if (state.generation !== generation && !signedOut()) {
        if (confirmed && state.generation === generation + 1) accept(confirmed);
        else void check();
      }
    }
  }

  function signedOut() {
    return state.status === "signed-out";
  }

  return {
    client,
    cache,
    check,
    invalidate,
    execute,
    hide,
    getState: () => state,
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    close() {
      if (closed) return;
      closed = true;
      listeners.clear();
      cache.clear();
      client?.close();
    },
  };
}

export type SessionStore = ReturnType<typeof createSessionStore>;
export type Session = {
  client: SessionClient;
  snapshot: Snapshot;
  store: SessionStore;
};
