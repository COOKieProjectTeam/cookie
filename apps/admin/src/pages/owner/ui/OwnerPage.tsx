import {
  useEffect,
  useRef,
  useState,
  useSyncExternalStore,
  type ComponentProps,
  type SubmitEvent,
} from "react";
import { Link } from "react-router";
import type { Failure, Snapshot } from "@/shared/api";
import { enrollment, problem, type Action } from "../model/activation";
import type { OwnerSession } from "../model/session";

function useSeconds(until: number) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    setNow(Date.now());
    if (until <= Date.now()) return;
    const timer = setInterval(() => {
      setNow(Date.now());
      if (Date.now() >= until) clearInterval(timer);
    }, 1000);
    return () => clearInterval(timer);
  }, [until]);
  return Math.max(0, Math.ceil((until - now) / 1000));
}

function Status({ session }: { session: OwnerSession }) {
  const { phase, signedOut, failure } = session.getState();
  const seconds = useSeconds(failure?.retryAt ?? 0);
  if (phase === "unsupported")
    return (
      <>
        <h1>Вход владельца</h1>
        <p>
          Откройте админку по HTTPS в браузере с поддержкой Web Locks и
          BroadcastChannel.
        </p>
      </>
    );
  if (phase === "unavailable")
    return (
      <>
        <h1>{signedOut ? "Вы вышли" : "Не удалось проверить сессию"}</h1>
        <p role="alert">
          {failure?.status === 403 || failure?.status === 401
            ? "Доступ запрещён. Проверьте адрес админки."
            : "Сервис недоступен. Повторите проверку позже."}
        </p>
        <button type="button" disabled={seconds > 0} onClick={session.refresh}>
          Проверить сессию{seconds ? " через " + seconds + " с" : ""}
        </button>
      </>
    );
  return (
    <p role="status">
      {phase === "saving" ? "Отправляем данные…" : "Проверяем сессию…"}
    </p>
  );
}

type PageProps = { session: OwnerSession; activation?: boolean };
export function OwnerPage({ session, activation = false }: PageProps) {
  const { phase, snapshot, formKey, conflict, failure } = useSyncExternalStore(
    session.subscribe,
    session.getState,
  );
  const ready = phase === "ready";
  return (
    <main>
      <div className="brand" lang="en">
        Ritoma <span>Admin</span>
      </div>
      {ready ? null : <Status session={session} />}
      {ready && conflict && (
        <p role="alert">
          Состояние сессии изменилось или доступ запрещён. Если активация уже
          начата, завершите её в исходном браузере.
        </p>
      )}
      {snapshot && (
        <OwnerForm
          key={formKey + (activation ? "activate" : "login")}
          session={session}
          activation={activation}
          original={snapshot}
          ready={ready}
          paused={phase === "unavailable" && failure?.status === 503}
        />
      )}
    </main>
  );
}

function Field({
  label,
  hint,
  ...input
}: ComponentProps<"input"> & { label: string; hint?: string }) {
  const id = input.name + "-hint";
  return (
    <div>
      <label htmlFor={input.name}>{label}</label>
      {hint && (
        <p id={id} className="hint">
          {hint}
        </p>
      )}
      <input
        {...input}
        required
        id={input.name}
        spellCheck={false}
        autoCapitalize="none"
        aria-describedby={
          input["aria-invalid"] ? "owner-error" : hint ? id : undefined
        }
      />
    </div>
  );
}

const title = {
  login: "Вход владельца",
  start: "Активация доступа",
  confirm: "Настройка приложения",
  logout: "Вы вошли как владелец",
};
const button = {
  login: "Войти",
  start: "Получить ключ",
  confirm: "Подтвердить активацию",
  logout: "Выйти",
};
type Step = Action | "complete";
type Props = PageProps & {
  original: Snapshot;
  ready: boolean;
  paused: boolean;
};
function OwnerForm({ session, activation, original, ready, paused }: Props) {
  const [step, setStep] = useState<Step>(
    original.authenticated ? "logout" : activation ? "start" : "login",
  );
  const [setup, setSetup] = useState<ReturnType<typeof enrollment>>(null);
  const canSubmit = ready || (step === "logout" && paused);
  const [notice, setNotice] = useState("");
  const [invalid, setInvalid] = useState<"password" | "confirmPassword" | null>(
    null,
  );
  const [retryAt, setRetryAt] = useState(0);
  const seconds = useSeconds(retryAt);
  const alert = useRef<HTMLParagraphElement>(null);
  const heading = useRef<HTMLHeadingElement>(null);
  const previousStep = useRef<Step | null>(null);
  const lastField = useRef<HTMLInputElement | null>(null);
  useEffect(() => {
    if (!ready) return;
    if (previousStep.current === step && lastField.current?.isConnected)
      lastField.current.focus();
    else if (notice && !invalid) alert.current?.focus();
    else if (previousStep.current !== step) heading.current?.focus();
    previousStep.current = step;
  }, [step, notice, invalid, ready]);
  useEffect(() => {
    if (!setup) return;
    const timer = setTimeout(
      () => {
        setSetup(null);
        setStep("start");
        setNotice("Срок настройки истёк. Запросите новый секрет у оператора.");
      },
      Math.max(0, setup.expiresAt.getTime() - Date.now()),
    );
    return () => clearTimeout(timer);
  }, [setup]);

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!canSubmit || step === "complete" || Date.now() < retryAt) return;
    const form = event.currentTarget;
    const data = new FormData(form);
    const field = (name: string) => String(data.get(name) ?? "");
    const password = field("password");
    if (step === "start") {
      const length = Array.from(password.normalize("NFC")).length;
      if (length < 15 || length > 128) {
        setInvalid("password");
        setNotice("Пароль должен содержать от 15 до 128 символов.");
        form.querySelector<HTMLInputElement>("#password")?.focus();
        return;
      }
      if (password !== field("confirmPassword")) {
        setInvalid("confirmPassword");
        setNotice("Пароли не совпадают. Повторите новый пароль.");
        form.querySelector<HTMLInputElement>("#confirmPassword")?.focus();
        return;
      }
    }
    form.reset();
    lastField.current = null;
    setInvalid(null);
    setNotice("");
    const failed = (error: Failure, invalidated: boolean) => {
      setNotice(problem(step, error));
      setRetryAt(error.retryAt);
      if (step === "confirm" && (!error.status || error.status >= 500)) {
        if (!invalidated) {
          setNotice(
            "Код не отправлен. После проверки сессии введите новый код из приложения.",
          );
          return;
        }
        setSetup(null);
        setStep("start");
      }
    };
    switch (step) {
      case "start":
        void session.submit(
          original,
          (api) =>
            api.startActivation(original, {
              secret: field("secret"),
              password,
            }),
          (result) => {
            const value = enrollment(result);
            if (!value) {
              setNotice("Ключ недоступен. Запросите новый секрет у оператора.");
              return;
            }
            setSetup(value);
            setStep("confirm");
          },
          failed,
        );
        break;
      case "confirm":
        void session.submit(
          original,
          (api) => api.confirmActivation(original, { code: field("code") }),
          () => {
            setSetup(null);
            setStep("complete");
          },
          failed,
        );
        break;
      case "login":
        void session.submit(
          original,
          (api) =>
            api.login(original, {
              login: field("login"),
              password,
              secondFactor: field("secondFactor"),
            }),
          (next) => next,
          failed,
        );
        break;
      case "logout":
        void session.logout(original, failed);
    }
  }

  if (!ready && step === "logout" && !paused) return null;
  if (step === "complete")
    return ready ? (
      <>
        <h1 tabIndex={-1} ref={heading}>
          Доступ активирован
        </h1>
        <p>
          Дождитесь следующего кода в приложении и войдите отдельно. Код
          подтверждения уже использован.
        </p>
        <Link to="/login" replace>
          Перейти ко входу
        </Link>
      </>
    ) : null;

  return (
    <div
      hidden={!canSubmit}
      onFocusCapture={(event) => {
        lastField.current =
          event.target instanceof HTMLInputElement ? event.target : null;
      }}
    >
      {ready && (
        <h1 tabIndex={-1} ref={heading}>
          {title[step]}
        </h1>
      )}
      {step === "start" && (
        <p>
          Введите одноразовый секрет от оператора в течение 30 минут после
          выдачи. Завершите настройку в этом же браузере.
        </p>
      )}
      {step === "confirm" && (
        <>
          {ready && setup && (
            <>
              <p>
                Добавьте запись Ritoma Admin в приложение для аутентификации.
                Введите ключ вручную и выберите код по времени (TOTP).
              </p>
              <div className="manual">
                <strong>Ключ настройки</strong>
                <code>{setup.key}</code>
                <span>SHA-1 · 6 цифр · 30 секунд</span>
              </div>
              <p>
                Подтвердите до{" "}
                <time dateTime={setup.expiresAt.toISOString()}>
                  {setup.expiresAt.toLocaleTimeString("ru-RU")}
                </time>{" "}
                по местному времени. При уходе со страницы ключ исчезнет.
              </p>
            </>
          )}
          {!setup && (
            <p>
              Введите код в том браузере, где получили ключ. На настройку
              отведено 10 минут.
            </p>
          )}
        </>
      )}
      {notice && (
        <p role="alert" ref={alert} id="owner-error" tabIndex={-1}>
          {notice}
        </p>
      )}
      <form key={step} onSubmit={submit} method="post">
        {step === "start" && (
          <>
            <Field
              label="Секрет активации"
              name="secret"
              type="password"
              autoComplete="off"
              pattern="[A-Za-z0-9_\-]{43}"
              hint="43 символа из сообщения оператора."
            />
            <Field
              label="Новый пароль"
              aria-invalid={invalid === "password"}
              name="password"
              type="password"
              autoComplete="new-password"
              hint="От 15 до 128 символов."
            />
            <Field
              label="Повторите пароль"
              aria-invalid={invalid === "confirmPassword"}
              name="confirmPassword"
              type="password"
              autoComplete="new-password"
            />
          </>
        )}
        {step === "login" && (
          <>
            <Field
              label="Логин владельца"
              name="login"
              autoComplete="username"
              pattern="[a-z][a-z0-9._\-]{2,63}"
              hint="От 3 до 64 символов. Начните со строчной латинской буквы. Допустимы цифры, точка, дефис и подчёркивание."
            />
            <Field
              label="Пароль"
              name="password"
              type="password"
              autoComplete="current-password"
            />
          </>
        )}
        {(step === "login" || step === "confirm") && (
          <Field
            label="Код из приложения"
            hint="Введите 6 цифр текущего кода."
            name={step === "login" ? "secondFactor" : "code"}
            type="text"
            autoComplete="one-time-code"
            inputMode="numeric"
            pattern="[0-9]{6}"
          />
        )}
        <button type="submit" disabled={!canSubmit || seconds > 0}>
          {button[step]}
          {seconds ? " через " + seconds + " с" : ""}
        </button>
      </form>
      {step === "start" && (
        <button
          className="secondary"
          type="button"
          onClick={() => {
            setStep("confirm");
            setNotice("");
            setInvalid(null);
            setRetryAt(0);
          }}
        >
          Ключ уже добавлен
        </button>
      )}
      {step !== "logout" && (
        <>
          {step === "login" ? (
            <Link to="/activate">Активировать доступ</Link>
          ) : (
            <Link to="/login">Вернуться ко входу</Link>
          )}
          <p className="help">
            Забыли пароль или потеряли устройство? Обратитесь к оператору. После
            проверки личности он отзовёт ваши сеансы и выдаст новый секрет на
            сервере.
          </p>
        </>
      )}
    </div>
  );
}
