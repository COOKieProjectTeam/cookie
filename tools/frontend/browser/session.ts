import {
  BrowserApi,
  Configuration,
  ResponseError,
  type BrowserLogin,
  type BrowserSession,
} from "../../../build/generated/openapi/browser";

const scope = "ritoma.browser-session";

export class SessionChangedError extends Error {
  override name = "SessionChangedError";
}

export class SessionReadAfterLogoutError extends Error {
  override name = "SessionReadAfterLogoutError";
}

export class SessionUnavailableError extends Error {
  override name = "SessionUnavailableError";
  readonly status = 503;

  constructor(readonly retryAfterSeconds: number) {
    super("Session temporarily unavailable");
  }
}

// One client per tab. The callback clears private state, including in the writing tab.
export function createBrowserSessionClient(onInvalidate?: () => void) {
  const api = new BrowserApi(
    new Configuration({
      basePath: "",
      credentials: "same-origin",
      fetchApi: (url, init) =>
        fetch(url, {
          ...init,
          mode: "same-origin",
          redirect: "error",
          cache: "no-store",
          signal: AbortSignal.timeout(15_000),
        }),
    }),
  );
  const channel = new BroadcastChannel(scope);
  channel.onmessage = () => onInvalidate?.();
  let closed = false;
  let writing = false;
  let retryAt = 0;

  function ensureOpen() {
    if (closed) throw new Error("Session client closed");
  }

  // Reads may install the initial HttpOnly nonce. Hold the same origin-wide lock
  // through Set-Cookie and reconciliation, even when a mutation's outcome is unknown.
  async function locked(action: () => Promise<BrowserSession>) {
    ensureOpen();
    if (!navigator.locks) throw new Error("Session client requires Web Locks");
    return navigator.locks.request(scope, () => {
      ensureOpen();
      return action();
    });
  }

  function fail(error: unknown): never {
    if (error instanceof ResponseError && error.response.status === 503) {
      const value = Number(error.response.headers.get("Retry-After"));
      const seconds = Number.isSafeInteger(value) && value > 0 ? value : 1;
      retryAt = performance.now() + seconds * 1000;
      throw new SessionUnavailableError(seconds);
    }
    throw error;
  }

  async function snapshot() {
    const remaining = retryAt - performance.now();
    if (remaining > 0) {
      throw new SessionUnavailableError(Math.ceil(remaining / 1000));
    }
    return api.getBrowserSession().catch(fail);
  }

  async function beforeChange(operation: "login" | "logout", active: boolean) {
    // Reading first would replace the nonce of an unacknowledged login.
    // Only the original proof can cancel that specific attempt.
    if (operation === "logout" && !active) return;
    try {
      return await snapshot();
    } catch (error) {
      // The BFF checks the original proof even while refresh is paused.
      if (operation === "logout" && error instanceof SessionUnavailableError)
        return;
      throw error;
    }
  }

  function change(
    { authenticated, csrfToken }: BrowserSession,
    operation: "login" | "logout",
    send: (proof: string) => Promise<BrowserSession | void>,
  ) {
    return locked(async () => {
      const current = await beforeChange(operation, authenticated);
      ensureOpen();
      if (
        (operation === "login" && authenticated) ||
        (current &&
          ((operation === "login" && current.authenticated) ||
            current.csrfToken !== csrfToken))
      ) {
        onInvalidate?.();
        throw new SessionChangedError(
          "Session changed. Reload before continuing.",
        );
      }

      writing = true;
      try {
        const result = await send(csrfToken).catch(async (error: unknown) => {
          // A lost response may have installed cookies. Reconcile under lock,
          // never resubmit credentials or infer account identity from a boolean.
          if (
            !(error instanceof ResponseError) ||
            (error.response.status >= 500 && error.response.status !== 503)
          ) {
            await snapshot();
          }
          fail(error);
        });
        if (operation === "login") {
          // Acknowledge cookie delivery while the origin lock is still held.
          // A different account can also return authenticated=true.
          const confirmed = await snapshot();
          if (
            result?.authenticated !== true ||
            !result.csrfToken ||
            result.csrfToken === csrfToken ||
            confirmed?.authenticated !== true ||
            confirmed.csrfToken !== result.csrfToken
          ) {
            throw new SessionChangedError(
              "Login session could not be confirmed.",
            );
          }
          return confirmed;
        }
        // Logout acknowledged. The old session's refresh cooldown no longer
        // applies. If bootstrap fails, only the read needs to be retried.
        retryAt = 0;
        return await snapshot().catch((cause: unknown) => {
          throw new SessionReadAfterLogoutError(
            "Signed out. Reload session status.",
            { cause },
          );
        });
      } finally {
        writing = false;
        channel.postMessage("invalidate");
        if (closed) channel.close();
        else onInvalidate?.();
      }
    });
  }

  return {
    read: () => locked(snapshot),
    login(previous: BrowserSession, browserLogin: BrowserLogin) {
      return change(previous, "login", (xCSRFToken) =>
        api.loginBrowser({ xCSRFToken, browserLogin }),
      );
    },
    logout(previous: BrowserSession) {
      return change(previous, "logout", (xCSRFToken) =>
        api.logoutBrowser({ xCSRFToken }),
      );
    },
    close() {
      closed = true;
      channel.onmessage = null;
      if (!writing) channel.close();
    },
  };
}
