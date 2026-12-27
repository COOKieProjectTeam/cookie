import { useQuery } from "@tanstack/react-query";
import { useEffect } from "react";
import { logout, signed } from "@/shared/api";
import type { Navigation, Screen } from "../model/screen";
import { Back, Form, Loading } from "./controls";
import { Delete } from "./deletion";
import { Preferences } from "./profile";
import { ChangePassword, Sessions, TwoFactor } from "./security";

type Props = { scope: string; screen: Screen; nav: Navigation };

function Exit({ scope, nav }: Props) {
  return (
    <Form
      secondary
      label="Выйти из аккаунта"
      submit={async () => {
        await logout(scope);
        await nav.switchSession(undefined, {
          name: "home",
          signingOut: true,
          notice: "Вы вышли на этом устройстве. Ждём подтверждения от сервера.",
        });
      }}
    />
  );
}

export function Personal(props: Props) {
  const { scope, screen, nav } = props;
  const account = useQuery({
    queryKey: ["account", scope],
    retry: false,
    gcTime: 0,
    queryFn: ({ signal }) =>
      signed(scope, (api) => api.access.getCurrentAccount({ signal }), true),
    refetchOnWindowFocus: screen.name === "home",
  });
  const owner = account.data?.id;
  const { draft, remember } = nav;
  useEffect(() => {
    if (draft && owner && owner !== draft.owner) remember(undefined);
  }, [owner, draft, remember]);
  if (!account.data)
    return (
      <>
        <h1>Ваш аккаунт</h1>
        <Loading error={account.error} retry={() => account.refetch()} />
        {nav.receiptOwners.includes(scope) && (
          <button
            className="link"
            type="button"
            onClick={() => nav.go({ name: "status", owner: scope })}
          >
            Проверить статус удаления
          </button>
        )}
        <Exit {...props} />
      </>
    );
  const auth = { account: account.data, scope, nav };
  if (screen.name !== "home")
    return (
      <>
        <Back onClick={() => nav.go({ name: "home" })}>К аккаунту</Back>
        {screen.name === "password" && <ChangePassword {...auth} />}
        {screen.name === "sessions" && <Sessions {...auth} />}
        {screen.name === "two-factor" && <TwoFactor {...auth} />}
        {screen.name === "profile" && <Preferences scope={scope} nav={nav} />}
        {screen.name === "delete" && (
          <Delete
            scope={scope}
            nav={nav}
            email={account.data.email}
            twoFactor={account.data.twoFactorEnabled}
          />
        )}
      </>
    );
  const items: [string, Screen][] = [
    [
      draft?.owner === owner ? "Продолжить анкету" : "Настройки профиля",
      { name: "profile" },
    ],
    ["Сменить почту", { name: "send", action: "change" }],
    ["Сменить пароль", { name: "password" }],
    ["Двухфакторная защита", { name: "two-factor" }],
    ["Устройства", { name: "sessions" }],
  ];
  if (nav.receiptOwners.includes(scope))
    items.push(["Проверить статус удаления", { name: "status", owner: scope }]);
  if (nav.pending)
    items.splice(2, 0, [
      nav.pending.action === "reset"
        ? "Завершить восстановление"
        : "Подтвердить новую почту",
      { name: "verify", challenge: nav.pending },
    ]);
  return (
    <>
      <h1>Ваш аккаунт</h1>
      <p>{account.data.email}</p>
      <ul className="rows">
        {items.map(([label, page]) => (
          <li key={page.name}>
            <button type="button" onClick={() => nav.go(page)}>
              <span>
                {label}
                {page.name === "two-factor" && (
                  <small>
                    {account.data.twoFactorEnabled ? "Включена" : "Выключена"}
                  </small>
                )}
              </span>
              <span aria-hidden="true">→</span>
            </button>
          </li>
        ))}
      </ul>
      <div className="actions">
        <Exit {...props} />
        <button
          type="button"
          className="link warn"
          onClick={() => nav.go({ name: "delete" })}
        >
          Удалить аккаунт
        </button>
      </div>
    </>
  );
}
