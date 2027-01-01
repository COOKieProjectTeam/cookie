import { failureMessage, type Failure } from "@/shared/api";
import { domainHint } from "@/entities/account";
export { domainHint, emailIssue, passwordIssue } from "@/entities/account";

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
  mode: Factor | null = null,
): Issue {
  if (error.status === 401 && error.code === "SECOND_FACTOR_REQUIRED")
    return {
      field: "secondFactor",
      message: mode
        ? "Код не подошёл. Проверьте его или введите новый."
        : "Подтвердите действие вторым фактором.",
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
