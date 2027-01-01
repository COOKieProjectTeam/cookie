import type { Failure } from "@/shared/api";
import { failureMessage } from "@/shared/api";

export type Factor = "totp" | "recovery";
export type Issue = {
  message: string;
  field?:
    | "email"
    | "password"
    | "currentPassword"
    | "newPassword"
    | "code"
    | "secondFactor";
};

const domainHint = "Для регистрации нужна почта в домене .ru или .рф.";
export { domainHint };

export function emailIssue(
  email: string,
  restricted: boolean,
): Issue | undefined {
  if (!/^[^\s@]+@[^\s@]+$/.test(email))
    return { field: "email", message: "Введите адрес электронной почты." };
  if (restricted && !/[.。．｡](?:ru|рф|xn--p1ai)$/i.test(email))
    return { field: "email", message: domainHint };
}

export function passwordIssue(password: string): Issue | undefined {
  const normalized = password.normalize("NFC");
  const count = [...normalized].length;
  if (password.length > 1024 || count < 15 || count > 128)
    return {
      field: "newPassword",
      message: "Пароль должен содержать от 15 до 128 символов.",
    };
  if (/[\p{Cc}\p{Cs}\p{Zl}\p{Zp}]/u.test(normalized))
    return {
      field: "newPassword",
      message: "Уберите управляющие символы и переносы строк.",
    };
}

export function factorIssue(
  mode: Factor | null,
  value: string,
): Issue | undefined {
  if (mode === "totp" && !/^[0-9]{6}$/.test(value))
    return { field: "secondFactor", message: "Введите 6 цифр из приложения." };
  if (mode === "recovery" && !/^[a-f0-9]{32}$/i.test(value))
    return {
      field: "secondFactor",
      message: "Введите 32 символа резервного кода, от 0 до 9 и от A до F.",
    };
}

export function operationIssue(
  error: Failure,
  operation: "login" | "start" | "complete",
): Issue {
  if (error.status === 401 && error.code === "SECOND_FACTOR_REQUIRED")
    return {
      field: "secondFactor",
      message: "Нужен код из приложения или резервный код.",
    };
  if (error.status === 401 && operation === "login")
    return {
      message:
        "Не удалось войти. Проверьте почту, пароль и код, если он требуется.",
    };
  if (error.status === 401 && operation === "complete")
    return { message: "Проверьте код подтверждения и второй фактор." };
  switch (error.code) {
    case "EMAIL_DOMAIN_NOT_SUPPORTED":
      return { field: "email", message: domainHint };
    case "EMAIL_TOO_LONG":
      return { field: "email", message: "Адрес почты слишком длинный." };
    case "EMAIL_LOCAL_PART_UNSUPPORTED":
    case "INVALID_EMAIL_FORMAT":
      return { field: "email", message: "Проверьте адрес электронной почты." };
    case "PASSWORD_TOO_SHORT":
    case "PASSWORD_TOO_LONG":
    case "PASSWORD_INVALID_CHARACTERS":
      return {
        field: operation === "login" ? "password" : "newPassword",
        message: "Проверьте длину и символы пароля.",
      };
    case "INVALID_VERIFICATION_TOKEN":
      return {
        field: "code",
        message:
          "Код неверный, уже использован или истёк. Проверьте код или запросите новое письмо.",
      };
  }
  if (!error.status || (error.status >= 500 && error.status !== 503)) {
    if (operation === "start")
      return {
        message:
          "Не удалось подтвердить отправку. Проверьте почту и откройте ссылку из письма.",
      };
    if (operation === "complete")
      return {
        message:
          "Не удалось подтвердить результат. Попробуйте войти с новым паролем.",
      };
  }
  return { message: failureMessage(error) };
}
