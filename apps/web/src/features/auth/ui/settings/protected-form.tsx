import { useState, type ReactNode, type SubmitEvent } from "react";
import type { Session } from "@/entities/session";
import { failureMessage, type Failure } from "@/shared/api";
import { useCommand } from "../../model/use-command";
import {
  factorIssue,
  operationIssue,
  type Factor,
  type Issue,
} from "../../model/validate";
import { Alert, FactorField, Field, Submit } from "../fields";

export type SettingsProps = {
  session: Session;
  factor: boolean | undefined;
};

type Props<T> = SettingsProps & {
  label: string;
  enrolling?: boolean;
  fields?: (issue: Issue | undefined) => ReactNode;
  validate?: (data: FormData) => Issue | undefined;
  send: (password: string, factor: string, data: FormData) => Promise<T>;
  done: (value: T) => void;
  unknown: string;
  onUnknown?: () => void;
};

function credentialIssue(error: Failure, factor: boolean): Issue {
  if (error.status === 401 && error.code !== "INVALID_ACCESS_TOKEN") {
    if (factor)
      return {
        message:
          "Проверьте текущий пароль и второй фактор. Используйте свежий код.",
      };
    return { field: "currentPassword", message: "Проверьте текущий пароль." };
  }
  if (error.code === "EMAIL_DOMAIN_NOT_SUPPORTED")
    return { field: "email", message: "Нужна почта в домене .ru или .рф." };
  if (error.status === 400 && error.code.startsWith("EMAIL_"))
    return operationIssue(error, "start");
  if (error.status === 400 && error.code === "INVALID_EMAIL_FORMAT")
    return operationIssue(error, "start");
  if (error.status === 400 && error.code.startsWith("PASSWORD_"))
    return {
      field: "currentPassword",
      message: "Проверьте длину и символы текущего пароля.",
    };
  return { message: failureMessage(error) };
}

// Keep the command mounted while its own invalidation refreshes the account.
// Passwords and factors live only in uncontrolled fields until submission.
export function ProtectedForm<T>({
  session,
  factor,
  label,
  enrolling,
  fields,
  validate,
  send,
  done,
  unknown,
  onUnknown,
}: Props<T>) {
  const command = useCommand(session, {
    ready: factor !== undefined,
    onUnknown,
  });
  const [mode, setMode] = useState<Factor>("totp");
  // Keep the uncontrolled input mounted while this same session is checked.
  // Submission still requires a current account and current factor policy.
  const [lastFactor, rememberFactor] = useState(factor);
  if (factor !== undefined && factor !== lastFactor) rememberFactor(factor);

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (factor === undefined || command.busy || command.remaining) return;
    const form = event.currentTarget;
    const data = new FormData(form);
    const password = String(data.get("currentPassword") ?? "");
    const secondFactor = String(data.get("secondFactor") ?? "").trim();
    const issue =
      validate?.(data) ?? factorIssue(factor ? mode : null, secondFactor);
    if (issue) return command.setIssue(issue);
    void command.run(
      () => send(password, secondFactor, data),
      (value) => {
        form.reset();
        done(value);
      },
      (error) => {
        if (!error.status || error.status >= 500) {
          return { message: unknown };
        }
        return credentialIssue(error, factor);
      },
    );
  }

  return (
    <div ref={command.container}>
      <form method="post" onSubmit={submit}>
        <fieldset disabled={command.busy || factor === undefined}>
          {fields?.(command.issue)}
          <Field
            name="currentPassword"
            label="Текущий пароль"
            type="password"
            autoComplete="current-password"
            issue={command.issue}
          />
          {enrolling ? (
            <Field
              name="secondFactor"
              label="Код из приложения"
              inputMode="numeric"
              autoComplete="one-time-code"
              hint="Введите 6 цифр из приложения для аутентификации."
              issue={command.issue}
            />
          ) : (
            lastFactor && (
              <FactorField
                focusOnMount={false}
                mode={mode}
                change={(next) => {
                  command.setIssue(undefined);
                  setMode(next);
                }}
                issue={command.issue}
              />
            )
          )}
          <Alert issue={command.issue} />
          <Submit label={label} remaining={command.remaining} />
        </fieldset>
      </form>
    </div>
  );
}
