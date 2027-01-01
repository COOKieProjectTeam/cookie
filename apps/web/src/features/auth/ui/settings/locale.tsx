import { useState } from "react";
import { ReadError, useSessionQuery, type Session } from "@/entities/session";
import { failureMessage } from "@/shared/api";
import { useCommand } from "../../model/use-command";
import { Alert, Submit } from "../fields";

export function LocaleSettings({ session }: { session: Session }) {
  const { data, error, retry } = useSessionQuery(
    session,
    "locale",
    (client, snapshot) => client.locale(snapshot),
  );
  const command = useCommand(session);
  const [saved, setSaved] = useState(false);
  if (error) return <ReadError error={error} retry={retry} subject="язык" />;
  if (!data) return <p role="status">Загружаем язык…</p>;
  return (
    <div ref={command.container}>
      <form
        method="post"
        onSubmit={(event) => {
          event.preventDefault();
          const locale = String(
            new FormData(event.currentTarget).get("locale"),
          );
          setSaved(false);
          void command.run(
            () =>
              session.client.updateLocale(session.snapshot, {
                locale,
                version: data.version,
              }),
            () => setSaved(true),
            (failure) => ({
              message:
                failure.status === 409
                  ? "Язык уже изменился. Проверьте обновлённое значение и решите, сохранять ли его."
                  : failureMessage(failure),
            }),
          );
        }}
      >
        <fieldset disabled={command.busy}>
          <label htmlFor="locale">Язык аккаунта</label>
          <select
            id="locale"
            name="locale"
            key={data.version}
            defaultValue={data.locale}
            onChange={() => setSaved(false)}
          >
            <option value="ru">Русский</option>
            <option value="en">English</option>
          </select>
          <Alert issue={command.issue} />
          <Submit label="Сохранить язык" remaining={command.remaining} />
        </fieldset>
      </form>
      {saved && <p role="status">Язык сохранён.</p>}
    </div>
  );
}
