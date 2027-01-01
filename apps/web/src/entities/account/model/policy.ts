export const domainHint = "Для регистрации нужна почта в домене .ru или .рф.";

export function emailIssue(email: string, restricted: boolean) {
  const field = "email" as const;
  if (!/^[^\s@]+@[^\s@]+$/.test(email))
    return { field, message: "Введите адрес электронной почты." };
  if (restricted && !/[.。．｡](?:ru|рф|xn--p1ai)$/i.test(email))
    return { field, message: domainHint };
}

export function passwordIssue(password: string) {
  const field = "newPassword" as const;
  const lengthIssue = {
    field,
    message: "Пароль должен содержать от 15 до 128 символов.",
  };
  if (password.length > 1024) return lengthIssue;
  const normalized = password.normalize("NFC");
  const count = [...normalized].length;
  if (count < 15 || count > 128) return lengthIssue;
  if (/[\p{Cc}\p{Cs}\p{Zl}\p{Zp}]/u.test(normalized))
    return {
      field,
      message: "Уберите управляющие символы и переносы строк.",
    };
}
