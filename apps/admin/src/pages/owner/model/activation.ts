import type { Failure, Setup } from "@/shared/api";

export function enrollment({ totpUri, expiresAt }: Setup) {
  try {
    const uri = new URL(totpUri);
    const key = uri.searchParams.get("secret");
    if (
      uri.protocol === "otpauth:" &&
      uri.hostname === "totp" &&
      key &&
      /^[A-Z2-7]{32}$/.test(key) &&
      uri.searchParams.getAll("secret").length === 1 &&
      uri.searchParams.get("issuer") === "Ritoma Admin" &&
      uri.searchParams.get("algorithm") === "SHA1" &&
      uri.searchParams.get("digits") === "6" &&
      uri.searchParams.get("period") === "30" &&
      expiresAt.getTime() > Date.now()
    )
      return { key, expiresAt };
  } catch {
    // Never propagate an exception containing the provisioning URI.
  }
  return null;
}

export type Action = "start" | "confirm" | "login" | "logout";
export function problem(action: Action, { status }: Failure) {
  if (status === 429)
    return "Слишком много попыток. Дождитесь окончания паузы.";
  if (status === 400 || status === 413)
    return "Проверьте формат введённых данных.";
  if (status === 401) {
    if (action === "login")
      return "Не удалось войти. Проверьте логин и пароль, введите новый код из приложения.";
    if (action === "confirm")
      return "Код не принят. Проверьте время на устройстве и введите новый код.";
    if (action === "start")
      return "Секрет не принят. Проверьте его или запросите новый у оператора.";
    return "Нет доступа. Проверьте сессию.";
  }
  switch (action) {
    case "start":
      return "Нет подтверждения выдачи ключа. Если секрет уже использован, запросите новый у оператора.";
    case "confirm":
      return "Результат активации неизвестен. Попробуйте войти со следующим кодом из приложения.";
    case "logout":
      return "Выход не подтверждён. Повторите выход после проверки сессии.";
    case "login":
      return "Вход не подтверждён. Проверьте подключение и повторите вход с новым кодом.";
  }
}
