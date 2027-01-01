import type { ReactNode } from "react";
import { failureMessage } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { useSession } from "../model/context";
import type { Session } from "../model/store";

export function SessionGate({
  children,
}: {
  children: (session: Session) => ReactNode;
}) {
  const {
    status,
    store,
    snapshot,
    error,
    formKey,
    conflict,
    allowPausedLogout,
  } = useSession();
  const remaining = useSecondsLeft(error?.retryAt ?? 0);
  return (
    <>
      {status === "checking" && <p role="status">Проверяем сессию…</p>}
      {status === "unsupported" && (
        <p role="alert">
          Для входа нужен современный браузер с поддержкой Web Locks и
          BroadcastChannel. Откройте сайт по HTTPS.
        </p>
      )}
      {(status === "unavailable" || status === "signed-out") && store && (
        <>
          <p role="alert">
            {status === "signed-out"
              ? "Вы вышли из аккаунта. Не удалось проверить новую сессию."
              : "Не удалось проверить сессию."}{" "}
            {error && failureMessage(error)}
          </p>
          <button
            type="button"
            disabled={remaining > 0}
            onClick={store.invalidate}
          >
            Проверить сессию{remaining ? ` через ${remaining} с` : ""}
          </button>
          {allowPausedLogout && snapshot && (
            <button
              type="button"
              onClick={() => void store.logoutDuringPause(snapshot)}
            >
              Выйти
            </button>
          )}
        </>
      )}
      {store?.client && snapshot && (
        <div
          key={formKey}
          hidden={status !== "ready"}
          inert={status !== "ready"}
        >
          {conflict && (
            <p role="alert">Сессия изменилась. Повторите действие.</p>
          )}
          {children({ client: store.client, snapshot, store })}
        </div>
      )}
    </>
  );
}
