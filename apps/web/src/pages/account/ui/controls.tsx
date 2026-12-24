import { useEffect, useRef, useState, useId, type ReactNode } from "react";
import { ApiFailure, describeError } from "@/shared/api";

export function value(data: FormData, name: string) {
  return String(data.get(name) ?? "");
}
export function factor(data: FormData) {
  const secondFactor = value(data, "secondFactor").trim();
  return secondFactor ? { secondFactor } : {};
}
export function proof(data: FormData) {
  return { currentPassword: value(data, "currentPassword"), ...factor(data) };
}
export function useSeconds(until?: number) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!until || until <= Date.now()) {
      setNow(Date.now());
      return;
    }
    const id = setInterval(() => {
      setNow(Date.now());
      if (Date.now() >= until) clearInterval(id);
    }, 1000);
    return () => clearInterval(id);
  }, [until]);
  return until ? Math.max(0, Math.ceil((until - now) / 1000)) : 0;
}

type FormProps = {
  submit: (data: FormData) => Promise<void>;
  label: string;
  children?: ReactNode;
  twoFactor?: boolean;
  danger?: boolean;
  disabled?: boolean;
  secondary?: boolean;
};
export function Form({
  submit,
  label,
  children,
  twoFactor,
  danger,
  disabled,
  secondary,
}: FormProps) {
  const locked = useRef(false);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState("");
  const [retryAt, setRetryAt] = useState(0);
  const [needsFactor, setNeedsFactor] = useState(twoFactor);
  const error = useRef<HTMLParagraphElement>(null);
  const wait = useSeconds(retryAt);
  useEffect(() => {
    if (failure) error.current?.focus();
  }, [failure]);
  return (
    <form
      method="post"
      aria-busy={busy}
      onChange={(event) => {
        if (
          event.target instanceof HTMLInputElement &&
          event.target.name === "email"
        ) {
          setNeedsFactor(twoFactor);
          setFailure("");
        }
      }}
      onSubmit={async (event) => {
        event.preventDefault();
        if (locked.current || disabled || wait) return;
        const data = new FormData(event.currentTarget);
        const password = value(data, "newPassword");
        if (
          data.has("newPassword") &&
          (Array.from(password.normalize("NFC")).length < 15 ||
            Array.from(password.normalize("NFC")).length > 128)
        ) {
          setFailure("Пароль должен содержать от 15 до 128 символов.");
          return;
        }
        locked.current = true;
        setBusy(true);
        setFailure("");
        try {
          await submit(data);
        } catch (cause) {
          if (cause instanceof ApiFailure) {
            if (cause.retryAfter > 0)
              setRetryAt(Date.now() + cause.retryAfter * 1000);
            if (
              cause.code === "SECOND_FACTOR_REQUIRED" &&
              !data.has("secondFactor")
            )
              setNeedsFactor(true);
          }
          setFailure(describeError(cause));
        } finally {
          setBusy(false);
          locked.current = false;
        }
      }}
    >
      <fieldset disabled={busy}>
        {children}
        {needsFactor && <Factor />}
        {failure && (
          <p tabIndex={-1} ref={error} className="feedback error" role="alert">
            {failure}
          </p>
        )}
        <button
          type="submit"
          className={danger ? "primary danger" : secondary ? "link" : "primary"}
          disabled={disabled || wait > 0}
        >
          {busy
            ? "Подождите…"
            : wait
              ? "Повторить через " + wait + " с"
              : label}
        </button>
      </fieldset>
    </form>
  );
}

export function Password({
  create = false,
  login = false,
}: {
  create?: boolean;
  login?: boolean;
}) {
  const [show, setShow] = useState(false);
  const id = useId();
  return (
    <div>
      <div className="label-line">
        <label htmlFor={id}>
          {create ? "Новый пароль" : login ? "Пароль" : "Текущий пароль"}
        </label>
        <button
          className="link"
          type="button"
          aria-controls={id}
          aria-pressed={show}
          onClick={() => setShow(!show)}
        >
          {show ? "Скрыть" : "Показать"}
        </button>
      </div>
      <input
        id={id}
        name={create ? "newPassword" : "currentPassword"}
        type={show ? "text" : "password"}
        required
        autoComplete={create ? "new-password" : "current-password"}
        aria-describedby={create ? "password-help" : undefined}
      />
      {create && (
        <small id="password-help">
          От 15 до 128 символов. Подойдёт фраза из нескольких слов.
        </small>
      )}
    </div>
  );
}
export function Email({
  email = "",
  change = false,
}: {
  email?: string | undefined;
  change?: boolean;
}) {
  return (
    <label>
      {change ? "Новая почта" : "Электронная почта"}
      <input
        name="email"
        type="text"
        inputMode="email"
        autoCapitalize="none"
        spellCheck={false}
        autoComplete={change ? "email" : "username"}
        required
        defaultValue={email}
        placeholder="name@example.com"
      />
    </label>
  );
}
export function Factor({ enrolling = false }: { enrolling?: boolean }) {
  return (
    <label>
      Код из приложения
      <input
        name="secondFactor"
        type="text"
        inputMode={enrolling ? "numeric" : "text"}
        required
        pattern={enrolling ? "[0-9]{6}" : "[0-9]{6}|[a-fA-F0-9]{32}"}
        maxLength={enrolling ? 6 : 32}
        autoComplete="one-time-code"
        spellCheck={false}
        autoCapitalize="none"
      />
      <small>
        Введите новый шестизначный код.
        {!enrolling &&
          " Если нет доступа к приложению, подойдёт одноразовый резервный код из 32 знаков."}
      </small>
    </label>
  );
}
export function Back({
  onClick,
  children = "Назад",
}: {
  onClick: () => void;
  children?: ReactNode;
}) {
  return (
    <button type="button" className="link back" onClick={onClick}>
      <span aria-hidden="true">←</span> {children}
    </button>
  );
}
export function Loading({
  error,
  retry,
}: {
  error: unknown;
  retry: () => void;
}) {
  return error ? (
    <>
      <p role="alert" className="feedback error">
        {describeError(error)}
      </p>
      <button className="link" type="button" onClick={retry}>
        Повторить
      </button>
    </>
  ) : (
    <p role="status">Загружаем данные…</p>
  );
}
export function displayDate(date: Date) {
  return date.toLocaleString("ru-RU", {
    day: "numeric",
    month: "long",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}
