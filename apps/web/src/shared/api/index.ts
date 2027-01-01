import {
  BrowserOperationError,
  createBrowserSessionClient,
  SessionChangedError,
  SessionReadAfterLogoutError,
  SessionUnavailableError,
} from "../../../../../tools/frontend/browser/session";

export {
  createBrowserSessionClient,
  SessionChangedError,
  SessionReadAfterLogoutError,
};
export type SessionClient = ReturnType<typeof createBrowserSessionClient>;
export type Snapshot = Awaited<ReturnType<SessionClient["read"]>>;
export type Receipt = Awaited<ReturnType<SessionClient["startSignup"]>>;

// Only pass public codes and delays to the UI. A bare ResponseError may
// contain a diagnostic body, e.g. for a rejection at the gateway.
export function failureOf(error: unknown) {
  if (error instanceof SessionReadAfterLogoutError) error = error.cause;
  let status = 0;
  let code = "";
  let retryAt = 0;
  if (error instanceof SessionChangedError) status = 409;
  else if (
    error instanceof BrowserOperationError ||
    error instanceof SessionUnavailableError
  ) {
    status = error.status;
    if (error instanceof BrowserOperationError) code = error.code;
    if (error.retryAfterSeconds)
      retryAt = Date.now() + error.retryAfterSeconds * 1000;
  } else if (
    error &&
    typeof error === "object" &&
    "response" in error &&
    error.response instanceof Response
  ) {
    status = error.response.status;
  }
  return { status, code, retryAt };
}

export type Failure = ReturnType<typeof failureOf>;

export function failureMessage({ status }: Failure) {
  switch (status) {
    case 400:
    case 413:
      return "Проверьте введённые данные.";
    case 401:
    case 403:
      return "Доступ запрещён. Проверьте сессию и попробуйте снова.";
    case 409:
      return "Сессия изменилась. Повторите действие.";
    case 429:
      return "Слишком много запросов. Попробуйте позже.";
    case 503:
      return "Сервис временно недоступен. Попробуйте позже.";
    default:
      return "Не удалось получить ответ. Проверьте подключение.";
  }
}
