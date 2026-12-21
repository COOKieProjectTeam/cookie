import { useState } from "react";
import {
  ApiFailure,
  checkDeletion,
  clearReceipt,
  requestDeletion,
  savedScope,
  type DeletionReceipt,
} from "@/shared/api";
import type { Navigation } from "../model/screen";
import { Back, displayDate, Form, Password, proof } from "./controls";

export function Delete({
  nav,
  scope,
  email,
  twoFactor,
}: {
  scope: string;
  email: string;
  nav: Navigation;
  twoFactor: boolean;
}) {
  const [attempted, setAttempted] = useState(false);
  return (
    <>
      <h1>Удалить аккаунт?</h1>
      <p>
        Вы выйдете на всех устройствах. Данные профиля будут удалены. После
        отправки заявки отменить удаление нельзя.
      </p>
      <Form
        label="Удалить аккаунт"
        danger
        twoFactor={twoFactor}
        submit={async (data) => {
          setAttempted(true);
          const receipt = await requestDeletion(scope, proof(data));
          await nav.switchSession(
            undefined,
            receipt.statusAvailable === false
              ? {
                  name: "home",
                  notice:
                    "Заявка на удаление уже принята. Проверить статус можно только на устройстве, с которого отправили первую заявку.",
                }
              : { name: "status", receipt },
          );
        }}
      >
        <Password />
        <label className="check">
          <input type="checkbox" required />Я понимаю, что восстановить данные
          будет нельзя
        </label>
      </Form>
      <button
        type="button"
        className="link"
        onClick={() => nav.go({ name: "send", action: "reset", email })}
      >
        Забыли пароль?
      </button>
      {attempted && (
        <button
          className="link"
          type="button"
          onClick={() => nav.go({ name: "status" })}
        >
          Проверить, принята ли заявка
        </button>
      )}
    </>
  );
}

export function DeletionStatus({
  nav,
  scope,
  receipt,
}: {
  nav: Navigation;
  scope: string | undefined;
  receipt: DeletionReceipt | undefined;
}) {
  const [unconfirmed, setUnconfirmed] = useState(false);
  return (
    <>
      <Back onClick={() => nav.go({ name: "home" })} />
      <h1>Статус удаления</h1>
      <p>
        Данные для проверки сохранены только в этом браузере. Если очистить его
        хранилище, проверить статус здесь уже не получится.
      </p>
      {receipt && (
        <div className="feedback" role="status">
          <strong>
            {receipt.status === "DELETED"
              ? "Аккаунт удалён"
              : "Заявка принята, удаление продолжается"}
          </strong>
          <small>Заявка от {displayDate(receipt.requestedAt)}</small>
          {receipt.completedAt && (
            <small>Завершено {displayDate(receipt.completedAt)}</small>
          )}
        </div>
      )}
      <Form
        label="Проверить статус"
        submit={async () => {
          const answer = await checkDeletion(scope).catch((error) => {
            if (error instanceof ApiFailure && error.code === "NO_RECEIPT")
              setUnconfirmed(true);
            throw error;
          });
          setUnconfirmed(false);
          const current = await savedScope();
          if (current && current !== scope) return;
          await nav.switchSession(current, { name: "status", receipt: answer });
        }}
      />
      {(receipt?.status === "DELETED" || unconfirmed) && (
        <Form
          secondary
          label="Убрать статус из браузера"
          submit={async () => {
            await clearReceipt(scope);
            await nav.switchSession(scope, { name: "home" });
          }}
        >
          {unconfirmed && (
            <label className="check">
              <input type="checkbox" required />
              Убрать данные проверки без возможности восстановления. Это не
              отменит заявку.
            </label>
          )}
        </Form>
      )}
    </>
  );
}
