import { useState } from "react";
import { ReadError, useSessionQuery } from "@/entities/session";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { useCommand } from "../../model/use-command";
import {
  emailIssue,
  operationIssue,
  passwordIssue,
} from "../../model/validate";
import { Alert, Field, Submit } from "../fields";
import { ProtectedForm, type SettingsProps } from "./protected-form";

type CredentialsProps = SettingsProps & {
  completed: () => void;
  onUnknown: () => void;
};
export function PasswordSettings({
  session,
  factor,
  completed,
  onUnknown,
}: CredentialsProps) {
  return (
    <>
      <p>После смены пароля все сеансы завершатся.</p>
      <ProtectedForm
        session={session}
        factor={factor}
        fields={(issue) => (
          <Field
            name="newPassword"
            label="Новый пароль"
            type="password"
            autoComplete="new-password"
            hint="От 15 до 128 символов. Пробелы учитываются."
            issue={issue}
          />
        )}
        validate={(data) => passwordIssue(String(data.get("newPassword")))}
        label="Сменить пароль"
        send={(currentPassword, secondFactor, data) =>
          session.client.changePassword(session.snapshot, {
            currentPassword,
            newPassword: String(data.get("newPassword")),
            ...(secondFactor && { secondFactor }),
          })
        }
        done={completed}
        onUnknown={onUnknown}
        unknown="Результат смены пароля неизвестен. Проверьте вход с новым паролем."
      />
    </>
  );
}

export function EmailSettings({
  session,
  factor,
  completed,
  onUnknown,
}: CredentialsProps) {
  const [chosen, choose] = useState<string>();
  const { data, error, retry } = useSessionQuery(
    session,
    "email-changes",
    (client, snapshot) => client.pendingEmailChanges(snapshot),
  );
  const command = useCommand(session, {
    ready: !!data && factor !== undefined,
    onUnknown,
  });
  const challenges = data?.challenges ?? [];
  const current =
    challenges.find((item) => item.challengeId === chosen) ?? challenges[0];
  // Keep the same field only while rechecking the same session. A new
  // challenge key remounts it. Never copy the typed code into state.
  const [previous, remember] = useState<typeof current>();
  if ((data || error) && current !== previous) remember(current);
  const selected = data || error ? current : previous;
  const remaining = useSecondsLeft(selected?.expiresAt.getTime() ?? 0);
  return (
    <>
      <ProtectedForm
        session={session}
        factor={factor}
        label="Запросить код"
        fields={(issue) => (
          <Field
            name="email"
            label="Новая почта"
            type="text"
            inputMode="email"
            autoComplete="email"
            autoCapitalize="none"
            spellCheck={false}
            issue={issue}
          />
        )}
        validate={(data) => emailIssue(String(data.get("email")).trim(), false)}
        send={(currentPassword, secondFactor, data) =>
          session.client.startEmailChange(session.snapshot, {
            currentPassword,
            email: String(data.get("email")).trim(),
            ...(secondFactor && { secondFactor }),
          })
        }
        done={(receipt) => {
          choose(receipt.challengeId);
          command.setIssue(undefined);
        }}
        unknown="Не удалось подтвердить отправку. Проверьте почту и список запросов в этом сеансе."
      />
      <h3>Подтверждение новой почты</h3>
      {error ? (
        <ReadError error={error} retry={retry} subject="запросы смены почты" />
      ) : !data && !selected ? (
        <p role="status">Проверяем запросы…</p>
      ) : !selected ? (
        <p>В этом сеансе нет запросов на смену почты.</p>
      ) : (
        <div ref={command.container} hidden={!data}>
          <p role="status">
            Если смена адреса доступна, вы получите письмо с кодом. Введите его
            в этом сеансе. После подтверждения понадобится вход с новой почтой.
          </p>
          <form
            method="post"
            onSubmit={(event) => {
              event.preventDefault();
              if (!data || selected.expiresAt.getTime() <= Date.now()) return;
              const code = String(
                new FormData(event.currentTarget).get("code") ?? "",
              ).trim();
              if (!/^\d{6}$/.test(code))
                return command.setIssue({
                  field: "code",
                  message: "Введите 6 цифр из письма.",
                });
              void command.run(
                () =>
                  session.client.completeEmailChange(session.snapshot, {
                    challengeId: selected.challengeId,
                    code,
                  }),
                completed,
                (failure) =>
                  !failure.status || failure.status >= 500
                    ? {
                        message:
                          "Не удалось подтвердить смену почты. Проверьте адрес в аккаунте или попробуйте войти с новым адресом.",
                      }
                    : operationIssue(failure, "complete"),
              );
            }}
          >
            <fieldset disabled={!data || command.busy}>
              <label htmlFor="challenge">
                Запрос и срок действия по вашему времени
              </label>
              <select
                id="challenge"
                value={selected.challengeId}
                onChange={(event) => {
                  choose(event.target.value);
                  command.setIssue(undefined);
                }}
              >
                {challenges.map(({ challengeId, expiresAt }) => (
                  <option value={challengeId} key={challengeId}>
                    {challengeId.slice(0, 8)} · до{" "}
                    {expiresAt.toLocaleString("ru-RU")}
                  </option>
                ))}
              </select>
              {remaining ? (
                <>
                  <Field
                    key={selected.challengeId}
                    name="code"
                    label="Код из письма"
                    inputMode="numeric"
                    autoComplete="one-time-code"
                    issue={command.issue}
                  />
                  <Submit
                    label="Подтвердить новую почту"
                    remaining={command.remaining}
                  />
                </>
              ) : (
                <p role="alert">Код истёк. Запросите новое письмо.</p>
              )}
              <Alert issue={command.issue} />
            </fieldset>
          </form>
        </div>
      )}
    </>
  );
}
