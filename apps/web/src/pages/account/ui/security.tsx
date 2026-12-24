import { useQuery } from "@tanstack/react-query";
import { useState, useRef, useEffect, type FocusEvent } from "react";
import {
  forgetSession,
  signed,
  type CurrentAccount,
  type TwoFactorSetup,
  type AccountSession,
} from "@/shared/api";
import type { Navigation } from "../model/screen";
import { pendingMail } from "../model/pending-mail";
import {
  Back,
  displayDate,
  Factor,
  Form,
  Loading,
  Password,
  proof,
  useSeconds,
  value,
} from "./controls";

type Authenticated = {
  scope: string;
  nav: Navigation;
  account: CurrentAccount;
};
export function ChangePassword({ scope, nav, account }: Authenticated) {
  return (
    <>
      <h1>Сменить пароль</h1>
      <p className="intro">
        После смены пароля войдите заново на всех устройствах.
      </p>
      <Form
        label="Сохранить пароль"
        twoFactor={account.twoFactorEnabled}
        submit={async (data) => {
          await signed(scope, (api) =>
            api.access.changeAccountPassword({
              passwordChange: {
                ...proof(data),
                newPassword: value(data, "newPassword"),
              },
            }),
          );
          await forgetSession(scope);
          await nav.switchSession(undefined, {
            name: "home",
            email: account.email,
            notice: "Пароль изменён. Войдите с новым паролем.",
          });
        }}
      >
        <Password />
        <Password create />
      </Form>
      <button
        type="button"
        className="link"
        onClick={() =>
          nav.go({ name: "send", action: "reset", email: account.email })
        }
      >
        Забыли пароль?
      </button>
    </>
  );
}

export function Sessions({ scope, nav, account }: Authenticated) {
  const [selected, select] = useState<AccountSession | "all">();
  const [notice, setNotice] = useState("");
  const query = useQuery({
    queryKey: ["sessions", scope],
    retry: false,
    queryFn: ({ signal }) =>
      signed(scope, (api) => api.access.listAccountSessions({ signal }), true),
  });
  if (selected)
    return (
      <>
        <h1>{selected === "all" ? "Выйти везде?" : "Завершить сеанс?"}</h1>
        <p className="intro">
          {selected === "all"
            ? "Придётся войти заново, в том числе в этом браузере."
            : (selected.deviceId || "Устройство") +
              " · Вход " +
              displayDate(selected.createdAt)}
        </p>
        <Form
          twoFactor={account.twoFactorEnabled}
          label={
            selected === "all" ? "Выйти на всех устройствах" : "Завершить сеанс"
          }
          submit={async (data) => {
            const target =
              selected === "all" ? { all: true } : { sessionId: selected.id };
            await signed(scope, (api) =>
              api.access.revokeAccountSessions({
                sessionRevocation: { ...target, ...proof(data) },
              }),
            );
            if (selected === "all" || selected.current) {
              await forgetSession(scope);
              await nav.switchSession(undefined, {
                name: "home",
                notice: "Сеанс завершён.",
              });
            } else {
              await query.refetch();
              select(undefined);
              setNotice("Сеанс завершён.");
            }
          }}
        >
          <Password />
        </Form>
        <button
          className="link"
          type="button"
          onClick={() => select(undefined)}
        >
          Отмена
        </button>
      </>
    );
  return (
    <>
      <h1>Устройства</h1>
      <p>Проверьте, где открыт ваш аккаунт.</p>
      {notice && (
        <p role="status" className="feedback">
          {notice}
        </p>
      )}
      {query.isError || !query.data ? (
        <Loading error={query.error} retry={() => query.refetch()} />
      ) : (
        <>
          <ul className="rows">
            {query.data.sessions.map((item) => (
              <li key={item.id}>
                <div className="session">
                  <h2>
                    {item.deviceId || "Устройство"}{" "}
                    {item.current && <span>· Этот сеанс</span>}
                  </h2>
                  <small>Вход {displayDate(item.createdAt)}</small>
                  <small>
                    Последняя активность {displayDate(item.lastActivityAt)}
                  </small>
                  <small>Действует до {displayDate(item.expiresAt)}</small>
                  <button
                    type="button"
                    className="link"
                    onClick={() => select(item)}
                  >
                    Завершить сеанс
                  </button>
                </div>
              </li>
            ))}
          </ul>
          <button
            type="button"
            className="outline"
            onClick={() => select("all")}
          >
            Выйти на всех устройствах
          </button>
        </>
      )}
    </>
  );
}

type Step =
  | { mode: "start" | "rotate" | "disable" }
  | { mode: "confirm"; setup: TwoFactorSetup }
  | { mode: "codes"; codes: string[] };

export function TwoFactor({ scope, nav, account }: Authenticated) {
  const [step, advance] = useState<Step>({ mode: "start" });
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    heading.current?.focus();
  }, [step.mode]);
  const selectText = (event: FocusEvent<HTMLElement>) =>
    window.getSelection()?.selectAllChildren(event.currentTarget);
  const seconds = useSeconds(
    step.mode === "confirm" ? step.setup.expiresAt.getTime() : undefined,
  );
  const home = () => nav.go({ name: "home" });
  if (step.mode === "codes")
    return (
      <>
        <h1 ref={heading} tabIndex={-1}>
          Сохраните коды
        </h1>
        <p>
          Каждый код заменяет код из приложения один раз. Сохраните их в
          менеджере паролей. Повторно посмотреть их нельзя.
        </p>
        <ul className="codes">
          {step.codes.map((code, index) => (
            <li key={index}>
              <code tabIndex={0} onFocus={selectText}>
                {code}
              </code>
            </li>
          ))}
        </ul>
        <button type="button" className="primary" onClick={home}>
          Коды сохранены
        </button>
      </>
    );
  if (step.mode === "confirm")
    return (
      <>
        <h1 ref={heading} tabIndex={-1}>
          Добавьте Ritoma
        </h1>
        {seconds > 0 ? (
          <>
            <p>
              В приложении-аутентификаторе выберите ввод ключа вручную. Укажите
              ключ ниже и код по времени (TOTP).
            </p>
            <code className="key" tabIndex={0} onFocus={selectText}>
              {step.setup.secret}
            </code>
            <small>
              Ключ действует ещё {Math.ceil(seconds / 60)} мин. Не передавайте
              его другим людям.
            </small>
            <Form
              label="Включить защиту"
              key="confirm"
              submit={(data) =>
                pendingMail.activate(
                  scope,
                  async () => {
                    const { recoveryCodes } = await signed(scope, (api) =>
                      api.factor.confirmTwoFactorSetup({
                        twoFactorProof: {
                          currentPassword: value(data, "currentPassword"),
                          secondFactor: value(data, "secondFactor"),
                        },
                      }),
                    );
                    advance({ mode: "codes", codes: recoveryCodes });
                  },
                  nav.invalidateEmailChange,
                )
              }
            >
              <Password />
              <Factor enrolling />
            </Form>
          </>
        ) : (
          <p role="alert">
            Срок действия ключа истёк. Начните настройку заново.
          </p>
        )}
        <Back onClick={() => advance({ mode: "start" })}>Начать заново</Back>
      </>
    );
  if (step.mode === "disable" || step.mode === "rotate") {
    const disable = step.mode === "disable";
    return (
      <>
        <h1 ref={heading} tabIndex={-1}>
          {disable ? "Отключить защиту?" : "Обновить коды?"}
        </h1>
        <p>
          {disable
            ? "Для входа будет достаточно пароля. Резервные коды станут недействительными."
            : "Старые резервные коды сразу перестанут действовать."}
        </p>
        <Form
          key={step.mode}
          label={disable ? "Отключить" : "Получить новые коды"}
          danger={disable}
          submit={async (data) => {
            const twoFactorProof = {
              currentPassword: value(data, "currentPassword"),
              secondFactor: value(data, "secondFactor"),
            };
            if (disable) {
              await signed(scope, (api) =>
                api.factor.disableTwoFactor({ twoFactorProof }),
              );
              nav.go({
                name: "home",
                notice: "Двухфакторная защита отключена.",
              });
            } else {
              const { recoveryCodes } = await signed(scope, (api) =>
                api.factor.rotateTwoFactorRecoveryCodes({ twoFactorProof }),
              );
              advance({ mode: "codes", codes: recoveryCodes });
            }
          }}
        >
          <Password />
          <Factor />
        </Form>
      </>
    );
  }
  return (
    <>
      <h1>Два шага для входа</h1>
      {account.twoFactorEnabled ? (
        <>
          <p>
            Защита включена. При входе нужен пароль и свежий код из приложения.
            Если вы только что вошли, дождитесь следующего кода.
          </p>
          <button
            type="button"
            className="primary"
            onClick={() => advance({ mode: "rotate" })}
          >
            Обновить резервные коды
          </button>
          <button
            type="button"
            className="link warn"
            onClick={() => advance({ mode: "disable" })}
          >
            Отключить защиту
          </button>
        </>
      ) : (
        <>
          <p>
            Защиту можно включить по желанию. Тогда для входа понадобятся пароль
            и код из приложения-аутентификатора с поддержкой TOTP. Защита
            включится после подтверждения кода, и другие сеансы завершатся.
          </p>
          <Form
            key="begin"
            label="Получить ключ"
            submit={async (data) => {
              const setup = await signed(scope, (api) =>
                api.factor.beginTwoFactorSetup({
                  twoFactorSetupRequest: {
                    currentPassword: value(data, "currentPassword"),
                  },
                }),
              );
              advance({ mode: "confirm", setup });
            }}
          >
            <Password />
          </Form>
        </>
      )}
    </>
  );
}
