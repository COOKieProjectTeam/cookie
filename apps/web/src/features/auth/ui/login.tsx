import { useState, type SubmitEvent } from "react";
import type { Session } from "@/entities/session";
import { useCommand } from "../model/use-command";
import {
  emailIssue,
  factorIssue,
  operationIssue,
  type Factor,
} from "../model/validate";
import { Alert, EmailField, FactorField, Field, Submit } from "./fields";

export function LoginForm({ session }: { session: Session }) {
  const { client, snapshot } = session;
  const command = useCommand(session);
  const [mode, setMode] = useState<Factor | null>(null);

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const email = String(data.get("email") ?? "").trim();
    const password = String(data.get("password") ?? "");
    const secondFactor = String(data.get("secondFactor") ?? "");
    const issue =
      emailIssue(email, false) ??
      (!password
        ? { field: "password" as const, message: "Введите пароль." }
        : factorIssue(mode, secondFactor));
    if (issue) return command.setIssue(issue);
    void command.run(
      () =>
        client.login(snapshot, {
          email,
          password,
          ...(mode && { secondFactor }),
        }),
      (confirmed) => confirmed,
      (error) => {
        if (
          !mode &&
          error.status === 401 &&
          error.code === "SECOND_FACTOR_REQUIRED"
        )
          setMode("totp");
        return operationIssue(error, "login", mode);
      },
    );
  }

  return (
    <div ref={command.container}>
      <form
        method="post"
        noValidate
        onSubmit={submit}
        onReset={() => {
          setMode(null);
          command.setIssue(undefined);
        }}
      >
        <fieldset disabled={command.busy}>
          <EmailField issue={command.issue} />
          <Field
            name="password"
            label="Пароль"
            type="password"
            autoComplete="current-password"
            issue={command.issue}
          />
          {mode && (
            <FactorField
              mode={mode}
              change={(next) => {
                command.setIssue(undefined);
                setMode(next);
              }}
              issue={command.issue}
            />
          )}
          <Alert issue={command.issue} />
          <Submit label="Войти" remaining={command.remaining} />
          {mode && (
            <button type="reset" className="link">
              Отменить вход
            </button>
          )}
        </fieldset>
      </form>
    </div>
  );
}
