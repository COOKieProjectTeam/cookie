import { useLayoutEffect, useRef, useState } from "react";
import { useSession } from "@/entities/session";
import type { SessionClient } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { ProtectedForm, type SettingsProps } from "./protected-form";

type Setup = Awaited<ReturnType<SessionClient["setupTwoFactor"]>>;
type Codes = Awaited<ReturnType<SessionClient["confirmTwoFactor"]>>;

export function FactorSettings(props: SettingsProps) {
  const { externalChanges } = useSession();
  // Keep the outcome across a concurrent write, but discard all secrets and
  // form inputs. SessionGate still resets this notice on a new proof.
  const [missingCodes, setMissingCodes] = useState(false);
  return (
    <FactorForm
      key={externalChanges}
      {...props}
      missingCodes={missingCodes}
      setMissingCodes={setMissingCodes}
    />
  );
}

function FactorForm({
  session,
  factor,
  missingCodes,
  setMissingCodes,
}: SettingsProps & {
  missingCodes: boolean;
  setMissingCodes: (missing: boolean) => void;
}) {
  const { client, snapshot } = session;
  const { writing } = useSession();
  const [setup, setSetup] = useState<Setup>();
  const [codes, setCodes] = useState<Codes>();
  const [action, choose] = useState<"disable" | "rotate">();
  const section = useRef<HTMLDivElement>(null);
  const previous = useRef(action);
  useLayoutEffect(() => {
    if (action === previous.current) return;
    const target = action
      ? "input[name=currentPassword]"
      : "button[name=" + previous.current + "]";
    section.current?.querySelector<HTMLElement>(target)?.focus();
    previous.current = action;
  }, [action]);
  const expires = useSecondsLeft(setup?.expiresAt.getTime() ?? 0);

  // Never bring back obsolete material if the factor changes twice. A
  // transient undefined during revalidation is not a new factor state.
  if (factor === false && codes) setCodes(undefined);
  if (factor === true && setup) setSetup(undefined);
  if (factor === false && action) choose(undefined);
  function issued(result: Codes) {
    setMissingCodes(false);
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
      <div ref={section}>
        <p role="status">Двухфакторная аутентификация включена.</p>
        {missingCodes && !action && (
          <p role="alert">Если коды не получены, запросите новый набор.</p>
        )}
        {!action ? (
          <div className="settings-actions">
            <button
              type="button"
              name="rotate"
              onClick={() => choose("rotate")}
            >
              Заменить резервные коды
            </button>
            <button
              type="button"
              name="disable"
              onClick={() => choose("disable")}
            >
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
              done={(result) => {
                if (result) issued(result);
                else {
                  setMissingCodes(false);
                  choose(undefined);
                }
              }}
              onUnknown={() => {
                if (rotate) setMissingCodes(true);
              }}
              unknown={
                rotate
                  ? "Новый набор не получен. Старые коды могли перестать работать. Проверьте доступ через приложение перед новой заменой."
                  : "Результат неизвестен. Проверьте состояние двухфакторной аутентификации."
              }
            />
            <button
              type="button"
              className="link"
              disabled={writing}
              onClick={() => choose(undefined)}
            >
              Отмена
            </button>
          </>
        )}
      </div>
    );
  }

  if (!setup)
    return (
      <>
        <p role="status">Двухфакторная аутентификация выключена.</p>
        {missingCodes && (
          <p role="alert">
            Подключение не подтверждено. Начните настройку заново с новым
            ключом.
          </p>
        )}
        <ProtectedForm
          key="setup"
          session={session}
          factor={factor}
          label="Настроить 2FA"
          send={(currentPassword) =>
            client.setupTwoFactor(snapshot, { currentPassword })
          }
          done={(result) => {
            setMissingCodes(false);
            setSetup(result);
          }}
          unknown="Ключ не получен. Проверьте состояние 2FA перед новой настройкой."
        />
      </>
    );

  return (
    <>
      {!expires && !writing ? (
        <p role="alert">Срок настройки истёк.</p>
      ) : (
        <>
          <p>
            Добавьте в приложение для аутентификации ключ для кодов по времени
            (TOTP). Никому его не сообщайте.
          </p>
          {factor === false && (
            <p>
              Ключ настройки — <code>{setup.secret}</code>
            </p>
          )}
          <p>
            Подтвердите до {setup.expiresAt.toLocaleTimeString("ru-RU")}. Другие
            сеансы завершатся, запросы на смену почты отменятся.
          </p>
          <ProtectedForm
            key="confirm"
            session={session}
            factor={factor === undefined ? undefined : true}
            enrolling
            label="Подключить 2FA"
            send={(currentPassword, secondFactor) =>
              client.confirmTwoFactor(snapshot, {
                currentPassword,
                secondFactor,
              })
            }
            done={issued}
            onUnknown={() => {
              // The preflight may have failed before any local write.
              // A competing setup could already have replaced this key.
              setSetup(undefined);
              setMissingCodes(true);
            }}
            unknown="Проверьте состояние 2FA. Если она включена, а коды не получены, запросите новый набор."
          />
        </>
      )}
      <button
        type="button"
        className="link"
        disabled={writing}
        onClick={() => setSetup(undefined)}
      >
        Закрыть настройку
      </button>
    </>
  );
}
