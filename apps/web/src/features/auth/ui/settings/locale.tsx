import { useState } from "react";
import { ReadError, useSessionQuery } from "@/entities/session";
import { failureMessage } from "@/shared/api";
import { useCommand } from "../../model/use-command";
import { Alert, Submit } from "../fields";
import type { SettingsProps } from "./protected-form";

export function LocaleSettings({ session, factor }: SettingsProps) {
  const { data, error, retry } = useSessionQuery(
    session,
    "locale",
    (client, snapshot) => client.locale(snapshot),
  );
  const command = useCommand(session, {
    ready: !!data && factor !== undefined,
    keepOnConflict: true,
  });
  const [saved, setSaved] = useState<number>();
  const [draft, setDraft] = useState<typeof data>();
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
          setSaved(undefined);
          void command.run(
            () =>
              session.client.updateLocale(session.snapshot, {
                locale,
                version: data.version,
              }),
            (updated) => setSaved(updated.version),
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
            value={draft?.version === data.version ? draft.locale : data.locale}
            onChange={(event) => {
              setSaved(undefined);
              setDraft({ locale: event.target.value, version: data.version });
            }}
          >
            <option value="ru">Русский</option>
            <option value="en">English</option>
          </select>
          <Alert issue={command.issue} />
          <Submit label="Сохранить язык" remaining={command.remaining} />
        </fieldset>
      </form>
      {saved === data.version && <p role="status">Язык сохранён.</p>}
    </div>
  );
}
