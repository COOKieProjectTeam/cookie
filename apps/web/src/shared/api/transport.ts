import {
  AccountAccessApi,
  AuthApi,
  Configuration,
  EmailActionsApi,
  HealthApi,
  NotificationsApi,
  ProfileApi,
  TwoFactorApi,
} from "@ritoma/public-client";

export class ApiFailure extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    readonly retryAfter = 0,
  ) {
    super("Account request failed");
  }
}

function endpoint() {
  const url = new URL(
    import.meta.env.VITE_API_BASE_URL || "/v1",
    window.location.origin,
  );
  const local =
    url.protocol === "http:" &&
    ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
  if (
    (url.protocol !== "https:" && !local) ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  )
    throw new Error("Invalid API origin");
  return url.href.replace(/\/$/, "");
}

export function client(token?: string) {
  const config = new Configuration({
    basePath: endpoint(),
    ...(token ? { accessToken: token } : {}),
    credentials: "omit",
    fetchApi: async (url, init) => {
      const timeout = AbortSignal.timeout(15000);
      return fetch(url, {
        ...init,
        cache: "no-store",
        redirect: "error",
        referrerPolicy: "no-referrer",
        signal: init?.signal
          ? AbortSignal.any([init.signal, timeout])
          : timeout,
      });
    },
    middleware: [
      {
        async post({ response }) {
          if (response.ok) return;
          const failure = await response.json().catch(() => null);
          const seconds = Number(response.headers.get("Retry-After"));
          throw new ApiFailure(
            response.status,
            typeof failure?.code === "string" ? failure.code : "",
            Number.isSafeInteger(seconds) && seconds > 0 ? seconds : 0,
          );
        },
      },
    ],
  });
  return {
    auth: new AuthApi(config),
    mail: new EmailActionsApi(config),
    health: new HealthApi(config),
    access: new AccountAccessApi(config),
    factor: new TwoFactorApi(config),
    profile: new ProfileApi(config),
    reminders: new NotificationsApi(config),
  };
}

export function describeError(error: unknown): string {
  if (!(error instanceof ApiFailure))
    return "Не удалось получить ответ. Проверьте подключение и повторите попытку.";
  if (error.code === "NEEDS_NEW_PREVIEW")
    return "Срок расчёта истёк или данные изменились. Проверьте анкету и повторите расчёт.";
  if (error.code === "ATTEMPT_IN_PROGRESS")
    return "Анкета уже принята. Вернитесь в профиль, чтобы проверить статус.";
  if (error.code === "TARGET_WEIGHT")
    return "Выберите целевой вес в соответствии с направлением изменения веса.";
  if (
    error.code === "INVALID_EMAIL_FORMAT" ||
    error.code === "EMAIL_TOO_LONG" ||
    error.code === "EMAIL_LOCAL_PART_UNSUPPORTED"
  )
    return "Проверьте адрес. До @ подходят только латинские буквы, цифры и допустимые знаки.";
  if (error.code === "SECOND_FACTOR_REQUIRED")
    return "Нужен новый код из приложения или неиспользованный резервный код.";
  if (error.code === "INVALID_VERIFICATION_TOKEN")
    return "Код неверный, уже использован или истёк. Проверьте письмо или запросите новый код.";
  if (error.code === "EMAIL_DOMAIN_NOT_SUPPORTED")
    return "Сейчас для нового адреса доступны только домены .ru и .рф.";
  if (error.code.startsWith("PASSWORD_"))
    return "Нужен пароль от 15 до 128 символов без переносов строк.";
  if (error.code === "EXPIRED_SESSION")
    return "Сессия завершена. Войдите снова.";
  if (error.code === "NO_RECEIPT")
    return "Подтверждения заявки пока нет. Если связь прервалась, проверьте статус позже.";
  if (error.status === 401)
    return "Не удалось подтвердить вход. Проверьте почту и пароль. После нескольких ошибок подождите перед повтором.";
  if (error.status === 403)
    return "Доступ закрыт. Проверьте статус удаления аккаунта.";
  if (error.status === 409)
    return "Данные изменились. Обновите страницу и проверьте их ещё раз.";
  if (error.status === 400) return "Проверьте введённые данные.";
  const wait =
    error.retryAfter > 0
      ? " Повторите через " + error.retryAfter + " с."
      : " Повторите позже.";
  return (
    (error.status === 429
      ? "Слишком много попыток."
      : "Сервис временно недоступен.") + wait
  );
}
