import { useState } from "react";
import { ReadError, useSessionQuery } from "@/entities/session";
import { ProtectedForm, type SettingsProps } from "./protected-form";

export function SessionSettings({ session, factor }: SettingsProps) {
  const { data, error, retry } = useSessionQuery(
    session,
    "sessions",
    (client, snapshot) => client.sessions(snapshot),
  );
  const [revoked, setRevoked] = useState(false);
  const [target, setTarget] = useState<string>();
  if (
    data &&
    target &&
    target !== "all" &&
    !data.sessions.some((item) => item.id === target)
  )
    setTarget(undefined);
  return (
    <>
      {error ? (
        <ReadError error={error} retry={retry} subject="сеансы" />
      ) : !data ? (
        <p role="status">Загружаем сеансы…</p>
      ) : (
        !data.sessions.length && <p>Нет активных сеансов.</p>
      )}
      <div hidden={!data?.sessions.length}>
        <ProtectedForm
          session={session}
          factor={data?.sessions.length ? factor : undefined}
          label="Завершить выбранные сеансы"
          fields={() => (
            <fieldset onChange={() => setRevoked(false)}>
              <legend>Выберите, где завершить работу</legend>
              {data?.sessions.map((item) => (
                <label key={item.id} className="choice">
                  <input
                    type="radio"
                    name="target"
                    value={item.id}
                    required
                    checked={target === item.id}
                    onChange={() => setTarget(item.id)}
                  />
                  <span>
                    <strong>
                      {item.current ? "Текущий сеанс" : "Другой сеанс"}
                    </strong>
                    {" · "}
                    {item.deviceId || item.id.slice(0, 8)}
                    <br />
                    Начало — {item.createdAt.toLocaleString("ru-RU")}
                    <br />
                    Активность — {item.lastActivityAt.toLocaleString("ru-RU")}
                    <br />
                    До {item.expiresAt.toLocaleString("ru-RU")}
                  </span>
                </label>
              ))}
              <label className="choice">
                <input
                  type="radio"
                  name="target"
                  value="all"
                  required
                  checked={target === "all"}
                  onChange={() => setTarget("all")}
                />
                Все сеансы, включая текущий
              </label>
            </fieldset>
          )}
          send={(currentPassword, secondFactor, fields) => {
            const target = String(fields.get("target"));
            return session.client.revokeSessions(session.snapshot, {
              currentPassword,
              ...(secondFactor && { secondFactor }),
              ...(target === "all" ? { all: true } : { sessionId: target }),
            });
          }}
          done={() => {
            setTarget(undefined);
            setRevoked(true);
          }}
          unknown="Результат неизвестен. Сверьте список активных сеансов."
        />
        {revoked && <p role="status">Сеанс завершён.</p>}
      </div>
    </>
  );
}
