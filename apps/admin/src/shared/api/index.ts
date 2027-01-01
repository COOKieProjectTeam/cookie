import {
  BrowserOperationError,
  createBrowserSessionClient,
  SessionChangedError,
  SessionReadAfterLogoutError,
  SessionUnavailableError,
} from "../../../../../tools/frontend/browser/session";

export {
  BrowserOperationError,
  createBrowserSessionClient,
  SessionReadAfterLogoutError,
  SessionUnavailableError,
};
export type OwnerClient = Pick<
  ReturnType<typeof createBrowserSessionClient>,
  | "read"
  | "startActivation"
  | "confirmActivation"
  | "login"
  | "logout"
  | "close"
>;
export type Snapshot = Awaited<ReturnType<OwnerClient["read"]>>;
export type Setup = Awaited<ReturnType<OwnerClient["startActivation"]>>;

// Neither raw responses nor exception messages belong in UI state.
export function failureOf(reason: unknown) {
  if (reason instanceof SessionReadAfterLogoutError) reason = reason.cause;
  let status = 0;
  let retryAt = 0;
  if (
    reason instanceof BrowserOperationError ||
    reason instanceof SessionUnavailableError
  ) {
    status = reason.status;
    if (reason.retryAfterSeconds)
      retryAt = Date.now() + 1000 * reason.retryAfterSeconds;
  } else if (reason instanceof SessionChangedError) status = 409;
  else if (
    reason &&
    typeof reason === "object" &&
    "response" in reason &&
    reason.response instanceof Response
  ) {
    status = reason.response.status;
  }
  return { status, retryAt };
}

export type Failure = ReturnType<typeof failureOf>;
