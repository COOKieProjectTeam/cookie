import { useState } from "react";
import type { Session } from "@/entities/session";
import { failureMessage, failureOf, type SessionClient } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { useCommand } from "../../model/use-command";
import { Alert, Submit } from "../fields";
import { ProtectedForm, type SettingsProps } from "./protected-form";

type Accepted = Awaited<ReturnType<SessionClient["requestDeletion"]>>;
type Lookup = Awaited<ReturnType<SessionClient["deletionStatus"]>>;
type Receipt = Lookup["receipts"][number];

export type DeletionResult = Accepted | "unknown";

export function DeletionSettings({
  session,
  factor,
  report,
}: SettingsProps & {
  report: (result: DeletionResult) => void;
}) {
  const [unresolved, setUnresolved] = useState(false);
  if (unresolved)
    return (
      <p role="alert">
        Результат удаления неизвестен. Сеанс ещё активен. Выйдите и проверьте
        статус удаления на странице входа в этом браузере, прежде чем отправлять
        новый запрос.
      </p>
    );

  return (
    <>
      <p>
        Удаление необратимо. Доступ к аккаунту будет закрыт на всех устройствах.
        Для проверки статуса сохраните cookie этого браузера.
      </p>
      <ProtectedForm
        session={session}
        factor={factor}
        fields={() => (
          <label className="choice">
            <input type="checkbox" name="confirmDeletion" required />
            Подтверждаю удаление моего аккаунта и данных
          </label>
        )}
        validate={(data) =>
          data.has("confirmDeletion")
            ? undefined
            : { message: "Сначала подтвердите удаление." }
        }
        label="Удалить аккаунт"
        send={async (currentPassword, secondFactor) => {
          try {
            return await session.client.requestDeletion(session.snapshot, {
              currentPassword,
              ...(secondFactor && { secondFactor }),
            });
          } catch (reason) {
            // Hand off before the store reconciles. A lost response can
            // already have ended this session and unmounted its form.
            const { status } = failureOf(reason);
            if (!status || status >= 500) {
              setUnresolved(true);
              report("unknown");
            }
            throw reason;
          }
        }}
        done={report}
        unknown="Проверьте статус удаления перед новым запросом."
      />
    </>
  );
}

export function DeletionStatus({
  session,
  result,
}: {
  session: Session;
  result?: DeletionResult;
}) {
  const command = useCommand(session);
  const [receipts, setReceipts] = useState<Receipt[]>([]);
  const [uncertain, setUncertain] = useState<boolean>();
  const [retryAt, setRetryAt] = useState(0);
  const delay = useSecondsLeft(retryAt);
  const remaining = Math.max(delay, command.remaining);
  function received(value: Lookup) {
    setRetryAt(Date.now() + (value.retryAfterSeconds ?? 0) * 1000);
    setUncertain(value.uncertain);
    // Each ticket is independent. A partial lookup may omit prior receipts.
    setReceipts((previous) => {
      const byId = new Map(
        previous.map((item) => [item.deletionRequestId, item]),
      );
      for (const receipt of value.receipts)
        byId.set(receipt.deletionRequestId, receipt);
      return Array.from(byId.values());
    });
  }

  return (
    <section aria-label="Статус удаления" ref={command.container}>
      <h2>Статус удаления аккаунта</h2>
      {result === "unknown" ? (
        <p role="alert">
          Ответ на запрос удаления не получен. Проверьте квитанции перед новым
          запросом.
        </p>
      ) : (
        result && (
          <p role="status">
            Запрос {result.deletionRequestId} принят{" "}
            {result.requestedAt.toLocaleString("ru-RU")}.
            {!result.statusAvailable && " Статус этого запроса недоступен."}
          </p>
        )
      )}
      <p className="hint">
        Проверить квитанции можно после выхода в том браузере, где вы запросили
        удаление.
      </p>
      <form
        method="post"
        onSubmit={(event) => {
          event.preventDefault();
          if (remaining || session.snapshot.authenticated) return;
          void command.run(
            () => session.client.deletionStatus(session.snapshot),
            received,
            (error) => ({
              message:
                error.code === "MISSING_BROWSER_RECEIPT"
                  ? "В этом браузере нет квитанции. Проверьте, где вы отправляли запрос и сохранены ли cookie."
                  : failureMessage(error),
            }),
          );
        }}
      >
        <fieldset disabled={command.busy}>
          <Alert issue={command.issue} />
          <Submit label="Проверить статус удаления" remaining={remaining} />
        </fieldset>
      </form>
      {uncertain && (
        <p role="alert">Получены неполные данные. Проверьте статус позже.</p>
      )}
      {uncertain === false && !receipts.length && (
        <p role="status">
          Доступных квитанций нет. Это не подтверждает удаление.
        </p>
      )}
      {receipts.length > 0 && (
        <div aria-live="polite">
          <h3>Полученные квитанции</h3>
          <ul>
            {receipts.map((receipt) => (
              <li key={receipt.deletionRequestId}>
                Запрос {receipt.deletionRequestId} от{" "}
                {receipt.requestedAt.toLocaleString("ru-RU")}.{" "}
                {receipt.status === "DELETED" && receipt.completedAt
                  ? "Аккаунт удалён " +
                    receipt.completedAt.toLocaleString("ru-RU") +
                    "."
                  : "Удаление в обработке."}
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}
