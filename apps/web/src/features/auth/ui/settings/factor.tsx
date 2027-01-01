import { useState } from "react";
import type { SessionClient } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { ProtectedForm, type SettingsProps } from "./protected-form";

type Setup = Awaited<ReturnType<SessionClient["setupTwoFactor"]>>;
type Codes = Awaited<ReturnType<SessionClient["confirmTwoFactor"]>>;

export function FactorSettings({ session, factor }: SettingsProps) {
  const { client, snapshot } = session;
  const [setup, setSetup] = useState<Setup>();
  const [codes, setCodes] = useState<Codes>();
  const [action, choose] = useState<"disable" | "rotate">();
  const expires = useSecondsLeft(setup?.expiresAt.getTime() ?? 0);
  function issued(result: Codes) {
    setSetup(undefined);
    choose(undefined);
    setCodes(result);
  }

  if (codes && factor !== false)
    return (
      <>
        <h3>Резервные коды</h3>
        <p role="status">
          Сохраните коды в безопасном месте. Каждый действует один раз. После
          закрытия снова увидеть этот набор нельзя.
        </p>
        {factor && (
          <ul aria-label="Резервные коды">
            {codes.recoveryCodes.map((code, index) => (
              <li key={index}>
                <code>{code}</code>
              </li>
            ))}
          </ul>
        )}
        <button type="button" onClick={() => setCodes(undefined)}>
          Закрыть коды
        </button>
      </>
    );

  if (factor || (factor === undefined && action)) {
    const rotate = action === "rotate";
    return (
      <>
        <p role="status">Двухфакторная аутентификация включена.</p>
        {!action ? (
          <div className="settings-actions">
            <button type="button" onClick={() => choose("rotate")}>
              Заменить резервные коды
            </button>
            <button type="button" onClick={() => choose("disable")}>
              Отключить 2FA
            </button>
          </div>
        ) : (
          <>
            <p>
              {rotate
                ? "Старые резервные коды перестанут работать."
                : "Для входа останется только пароль. Резервные коды перестанут работать."}
            </p>
            <ProtectedForm
              key={action}
              session={session}
              factor={factor}
              label={rotate ? "Получить новые коды" : "Подтвердить отключение"}
              send={async (currentPassword, secondFactor) => {
                const proof = { currentPassword, secondFactor };
                if (rotate) return client.rotateRecoveryCodes(snapshot, proof);
                await client.disableTwoFactor(snapshot, proof);
                return undefined;
              }}
              done={(result) => (result ? issued(result) : choose(undefined))}
              unknown={
                rotate
                  ? "Новый набор не получен. Старые коды могли перестать работать. Проверьте доступ через приложение перед новой заменой."
                  : "Результат неизвестен. Проверьте состояние двухфакторной аутентификации."
              }
            />
            <button
              type="button"
              className="link"
              onClick={() => choose(undefined)}
            >
              Отмена
            </button>
          </>
        )}
      </>
    );
  }

  if (!setup)
    return (
      <>
        <p role="status">Двухфакторная аутентификация выключена.</p>
        <ProtectedForm
          key="setup"
          session={session}
          factor={factor}
          label="Настроить 2FA"
          send={(currentPassword) =>
            client.setupTwoFactor(snapshot, { currentPassword })
          }
          done={setSetup}
          unknown="Ключ не получен. Проверьте состояние 2FA перед новой настройкой."
        />
      </>
    );

  return (
    <>
      {!expires ? (
        <p role="alert">Срок настройки истёк.</p>
      ) : (
        <>
          <p>
            Добавьте в приложение для аутентификации ключ для кодов по времени
            (TOTP). Никому его не сообщайте.
          </p>
          {factor === false && (
            <code aria-label="Ключ настройки">{setup.secret}</code>
          )}
          <p>
            Подтвердите до {setup.expiresAt.toLocaleTimeString("ru-RU")}. Другие
            сеансы завершатся, запросы на смену почты отменятся.
          </p>
          <ProtectedForm
            key="confirm"
            session={session}
            factor={true}
            enrolling
            label="Подключить 2FA"
            send={(currentPassword, secondFactor) =>
              client.confirmTwoFactor(snapshot, {
                currentPassword,
                secondFactor,
              })
            }
            done={issued}
            unknown="Проверьте состояние 2FA. Если она включена, а коды не получены, запросите новый набор."
          />
        </>
      )}
      <button
        type="button"
        className="link"
        onClick={() => setSetup(undefined)}
      >
        Закрыть настройку
      </button>
    </>
  );
}
