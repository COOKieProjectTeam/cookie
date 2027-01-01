import {
  BrowserApi,
  Configuration,
  ResponseError,
  type BrowserAccountDeletionRequest,
  type BrowserActivationConfirmation,
  type BrowserActivationStart,
  type BrowserEmailChallengeStart,
  type BrowserEmailChangeCompletion,
  type BrowserEmailChangeStart,
  type BrowserEmailSignupCompletion,
  type BrowserLocale,
  type BrowserLogin,
  type BrowserPasswordChange,
  type BrowserPasswordResetCompletion,
  type BrowserSessionRevocation,
  type BrowserTwoFactorProof,
  type BrowserTwoFactorSetupRequest,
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

export class BrowserOperationError extends Error {
  override name = "BrowserOperationError";

  constructor(
    readonly status: number,
    readonly code: string,
    readonly retryAfterSeconds?: number,
  ) {
    super("Browser operation failed (" + status + ")");
  }
}

function delaySeconds(response: Response) {
  const value = Number(response.headers.get("Retry-After"));
  return Number.isSafeInteger(value) && value > 0 ? value : 1;
}

// Do not pass an upstream diagnostic body or request credentials to the caller.
async function errorCode(response: Response) {
  const body: unknown = await response.json().catch(() => undefined);
  if (
    body &&
    typeof body === "object" &&
    "code" in body &&
    typeof body.code === "string" &&
    /^[A-Z][A-Z_0-9]{0,63}$/.test(body.code)
  )
    return body.code;
  return undefined;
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
  // Site actions have distinct rate limits. A throttled email or deletion
  // request must never prevent session reconciliation or explicit logout.
  const cooldowns = new Map<
    string,
    { until: number; status: number; code: string; proof: string | undefined }
  >();

  function publishInvalidation() {
    writing = false;
    channel.postMessage("invalidate");
    if (closed) channel.close();
    else onInvalidate?.();
  }

  function checkCooldown(operation: string, proof?: string) {
    const entry = cooldowns.get(operation);
    if (!entry || entry.proof !== proof) return;
    const remaining = entry.until - performance.now();
    if (remaining > 0)
      throw new BrowserOperationError(
        entry.status,
        entry.code,
        Math.ceil(remaining / 1000),
      );
    cooldowns.delete(operation);
  }

  function ensureOpen() {
    if (closed) throw new Error("Session client closed");
  }

  // Reads may install the initial HttpOnly nonce. Hold the same origin-wide lock
  // through Set-Cookie and reconciliation, even when a mutation's outcome is unknown.
  async function locked<T>(action: () => Promise<T>) {
    ensureOpen();
    if (!navigator.locks) throw new Error("Session client requires Web Locks");
    return navigator.locks.request(scope, () => {
      ensureOpen();
      return action();
    });
  }

  async function fail(
    error: unknown,
    operation?: string,
    proof?: string,
  ): Promise<never> {
    if (!(error instanceof ResponseError)) throw error;
    const response = error.response;
    const { status } = response;
    const code = await errorCode(response);
    if (
      status === 503 &&
      (!operation || operation === "login" || operation === "logout")
    ) {
      const seconds = delaySeconds(response);
      retryAt = performance.now() + seconds * 1000;
      throw new SessionUnavailableError(seconds);
    }
    if (status === 429 || status === 503) {
      const delay = delaySeconds(response);
      const reason = code ?? (status === 429 ? "RATE_LIMITED" : "UNAVAILABLE");
      if (operation && !closed)
        cooldowns.set(operation, {
          until: performance.now() + delay * 1000,
          status,
          code: reason,
          proof,
        });
      throw new BrowserOperationError(status, reason, delay);
    }
    if (code) throw new BrowserOperationError(status, code);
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
      checkCooldown(operation);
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
          return fail(error, operation);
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
        publishInvalidation();
      }
    });
  }

  // Bind even anonymous operations to the state observed by this tab. The
  // callback never receives the API or raw cookies and cannot bypass locking.
  function operation<T>(
    previous: BrowserSession,
    key: string,
    access: "active" | "anonymous" | "either",
    mutating: boolean,
    send: (proof: string) => Promise<T>,
  ) {
    const { authenticated, csrfToken } = previous;
    // Account-specific errors and delays do not carry over to a new login.
    const proof = access === "active" ? csrfToken : undefined;
    return locked(async () => {
      checkCooldown(key, proof);
      const current = await snapshot();
      ensureOpen();
      if (
        authenticated !== current.authenticated ||
        !csrfToken ||
        csrfToken !== current.csrfToken ||
        (access === "active" && !authenticated) ||
        (access === "anonymous" && authenticated)
      ) {
        onInvalidate?.();
        throw new SessionChangedError(
          "Session changed. Reload before continuing.",
        );
      }
      writing = mutating;
      try {
        const result = await send(csrfToken);
        ensureOpen();
        return result;
      } catch (error) {
        if (
          mutating &&
          !closed &&
          (!(error instanceof ResponseError) ||
            (error.response.status >= 500 && error.response.status !== 503))
        ) {
          // A lost response is ambiguous. Read state once, never replay a command.
          await snapshot();
        }
        if (
          !mutating &&
          error instanceof ResponseError &&
          (error.response.status === 401 || error.response.status === 403)
        )
          onInvalidate?.();
        return fail(error, key, proof);
      } finally {
        if (mutating) publishInvalidation();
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
    startActivation(
      previous: BrowserSession,
      browserActivationStart: BrowserActivationStart,
    ) {
      return operation(
        previous,
        "startActivation",
        "anonymous",
        true,
        (xCSRFToken) =>
          api.startBrowserActivation({ xCSRFToken, browserActivationStart }),
      );
    },
    confirmActivation(
      previous: BrowserSession,
      browserActivationConfirmation: BrowserActivationConfirmation,
    ) {
      return operation(
        previous,
        "confirmActivation",
        "anonymous",
        true,
        (xCSRFToken) =>
          api.confirmBrowserActivation({
            xCSRFToken,
            browserActivationConfirmation,
          }),
      );
    },
    config(previous: BrowserSession) {
      return operation(previous, "config", "either", false, () =>
        api.getBrowserConfig(),
      );
    },
    startSignup(
      previous: BrowserSession,
      browserEmailChallengeStart: BrowserEmailChallengeStart,
    ) {
      return operation(previous, "startSignup", "either", true, (xCSRFToken) =>
        api.startBrowserSignup({ xCSRFToken, browserEmailChallengeStart }),
      );
    },
    completeSignup(
      previous: BrowserSession,
      browserEmailSignupCompletion: BrowserEmailSignupCompletion,
    ) {
      return operation(
        previous,
        "completeSignup",
        "either",
        true,
        (xCSRFToken) =>
          api.completeBrowserSignup({
            xCSRFToken,
            browserEmailSignupCompletion,
          }),
      );
    },
    startPasswordReset(
      previous: BrowserSession,
      browserEmailChallengeStart: BrowserEmailChallengeStart,
    ) {
      return operation(
        previous,
        "startPasswordReset",
        "either",
        true,
        (xCSRFToken) =>
          api.startBrowserPasswordReset({
            xCSRFToken,
            browserEmailChallengeStart,
          }),
      );
    },
    completePasswordReset(
      previous: BrowserSession,
      browserPasswordResetCompletion: BrowserPasswordResetCompletion,
    ) {
      return operation(
        previous,
        "completePasswordReset",
        "either",
        true,
        (xCSRFToken) =>
          api.completeBrowserPasswordReset({
            xCSRFToken,
            browserPasswordResetCompletion,
          }),
      );
    },
    account(previous: BrowserSession) {
      return operation(previous, "account", "active", false, () =>
        api.getBrowserAccount(),
      );
    },
    sessions(previous: BrowserSession) {
      return operation(previous, "sessions", "active", false, () =>
        api.listBrowserSessions(),
      );
    },
    revokeSessions(
      previous: BrowserSession,
      browserSessionRevocation: BrowserSessionRevocation,
    ) {
      return operation(
        previous,
        "revokeSessions",
        "active",
        true,
        (xCSRFToken) =>
          api.revokeBrowserSessions({ xCSRFToken, browserSessionRevocation }),
      );
    },
    changePassword(
      previous: BrowserSession,
      browserPasswordChange: BrowserPasswordChange,
    ) {
      return operation(
        previous,
        "changePassword",
        "active",
        true,
        (xCSRFToken) =>
          api.changeBrowserPassword({ xCSRFToken, browserPasswordChange }),
      );
    },
    startEmailChange(
      previous: BrowserSession,
      browserEmailChangeStart: BrowserEmailChangeStart,
    ) {
      return operation(
        previous,
        "startEmailChange",
        "active",
        true,
        (xCSRFToken) =>
          api.startBrowserEmailChange({ xCSRFToken, browserEmailChangeStart }),
      );
    },
    pendingEmailChanges(previous: BrowserSession) {
      return operation(previous, "pendingEmailChanges", "active", false, () =>
        api.getBrowserEmailChanges(),
      );
    },
    completeEmailChange(
      previous: BrowserSession,
      browserEmailChangeCompletion: BrowserEmailChangeCompletion,
    ) {
      return operation(
        previous,
        "completeEmailChange",
        "active",
        true,
        (xCSRFToken) =>
          api.completeBrowserEmailChange({
            xCSRFToken,
            browserEmailChangeCompletion,
          }),
      );
    },
    setupTwoFactor(
      previous: BrowserSession,
      browserTwoFactorSetupRequest: BrowserTwoFactorSetupRequest,
    ) {
      return operation(
        previous,
        "setupTwoFactor",
        "active",
        true,
        (xCSRFToken) =>
          api.setupBrowserTwoFactor({
            xCSRFToken,
            browserTwoFactorSetupRequest,
          }),
      );
    },
    confirmTwoFactor(
      previous: BrowserSession,
      browserTwoFactorProof: BrowserTwoFactorProof,
    ) {
      return operation(
        previous,
        "confirmTwoFactor",
        "active",
        true,
        (xCSRFToken) =>
          api.confirmBrowserTwoFactor({ xCSRFToken, browserTwoFactorProof }),
      );
    },
    rotateRecoveryCodes(
      previous: BrowserSession,
      browserTwoFactorProof: BrowserTwoFactorProof,
    ) {
      return operation(
        previous,
        "rotateRecoveryCodes",
        "active",
        true,
        (xCSRFToken) =>
          api.rotateBrowserRecoveryCodes({ xCSRFToken, browserTwoFactorProof }),
      );
    },
    disableTwoFactor(
      previous: BrowserSession,
      browserTwoFactorProof: BrowserTwoFactorProof,
    ) {
      return operation(
        previous,
        "disableTwoFactor",
        "active",
        true,
        (xCSRFToken) =>
          api.disableBrowserTwoFactor({ xCSRFToken, browserTwoFactorProof }),
      );
    },
    locale(previous: BrowserSession) {
      return operation(previous, "locale", "active", false, () =>
        api.getBrowserLocale(),
      );
    },
    updateLocale(previous: BrowserSession, browserLocale: BrowserLocale) {
      return operation(previous, "updateLocale", "active", true, (xCSRFToken) =>
        api.updateBrowserLocale({ xCSRFToken, browserLocale }),
      );
    },
    requestDeletion(
      previous: BrowserSession,
      browserAccountDeletionRequest: BrowserAccountDeletionRequest,
      onRequestStart?: () => void,
    ) {
      return operation(
        previous,
        "requestDeletion",
        "active",
        true,
        async (xCSRFToken) => {
          // Establish and send back the HttpOnly marker before the irreversible
          // request. The server owns the per-account idempotency key and secret.
          await api.prepareBrowserDeletion({ xCSRFToken });
          ensureOpen();
          // A failed session read or marker preparation cannot submit a deletion.
          // After this point, even a failed reconciliation may hide a lost reply.
          onRequestStart?.();
          return api.requestBrowserDeletion({
            xCSRFToken,
            browserAccountDeletionRequest,
          });
        },
      );
    },
    deletionStatus(previous: BrowserSession) {
      return operation(
        previous,
        "deletionStatus",
        "anonymous",
        false,
        async (xCSRFToken) => {
          const response = await api.getBrowserDeletionStatusRaw({
            xCSRFToken,
          });
          const retryAfterSeconds = response.raw.headers.has("Retry-After")
            ? delaySeconds(response.raw)
            : undefined;
          if (retryAfterSeconds && !closed) {
            cooldowns.set("deletionStatus", {
              until: performance.now() + retryAfterSeconds * 1000,
              status: 429,
              code: "RATE_LIMITED",
              proof: undefined,
            });
          }
          return { ...(await response.value()), retryAfterSeconds };
        },
      );
    },
    close() {
      closed = true;
      cooldowns.clear();
      channel.onmessage = null;
      if (!writing) channel.close();
    },
  };
}
