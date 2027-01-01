import {
  useContext,
  useLayoutEffect,
  useRef,
  useState,
  type SubmitEvent,
} from "react";
import { Link, useNavigate } from "react-router";
import { useSession, type Session } from "@/entities/session";
import { useSecondsLeft } from "@/shared/lib/countdown";
import { MailContext, useLetter, type Letter } from "../model/mail";
import { useCommand } from "../model/use-command";
import {
  factorIssue,
  operationIssue,
  passwordIssue,
  type Factor,
} from "../model/validate";
import { Alert, FactorField, Field, Submit } from "./fields";
import { LogoutForm } from "./logout";

export function SignupWhileActive({ session }: { session: Session }) {
  return (
    <>
      <p>
        Вы уже вошли в аккаунт. Чтобы зарегистрироваться, выйдите и откройте
        письмо заново или используйте другой браузер.
      </p>
      <LogoutForm session={session} />
      <Link to="/account">Мой аккаунт</Link>
    </>
  );
}

export function VerifyLetter({ session }: { session: Session }) {
  const { formKey } = useSession();
  const delivery = useLetter(formKey);
  if (!delivery?.letter)
    return (
      <>
        <p role="alert">
          {delivery
            ? "Не удалось прочитать ссылку."
            : "Нет данных для подтверждения."}{" "}
          Откройте ссылку из письма заново или запросите новое письмо.
        </p>
        <Link to="/signup">Регистрация</Link>
        <Link to="/forgot-password">Восстановить пароль</Link>
        <Link to="/login">Войти</Link>
      </>
    );
  const { letter, version } = delivery;
  if (letter.action === "signup" && session.snapshot.authenticated)
    return <SignupWhileActive session={session} />;
  return <Confirmation key={version} session={session} letter={letter} />;
}

function Confirmation({
  session,
  letter,
}: {
  session: Session;
  letter: Letter;
}) {
  const navigate = useNavigate();
  const mailbox = useContext(MailContext);
  const { client, snapshot } = session;
  const { action } = letter;
  const reset = action === "reset";
  const request = "receipt" in letter ? letter : null;
  const challengeId =
    "receipt" in letter ? letter.receipt.challengeId : letter.challengeId;
  const expires = request?.receipt.expiresAt;
  const seconds = useSecondsLeft(expires?.getTime() ?? 0);
  const expired = expires && !seconds;
  const [mode, setMode] = useState<Factor | null>(null);
  const command = useCommand(session);
  const codeField = useRef<HTMLInputElement>(null);
  // Fill the live property only. defaultValue would put the code in the HTML.
  useLayoutEffect(() => {
    if (codeField.current && "code" in letter)
      codeField.current.value = letter.code;
  }, [letter]);

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (expires && expires.getTime() <= Date.now()) return;
    const data = new FormData(event.currentTarget);
    const code = String(data.get("code") ?? "");
    const newPassword = String(data.get("newPassword") ?? "");
    const secondFactor = String(data.get("secondFactor") ?? "");
    if (!/^[0-9]{6}$/.test(code))
      return command.setIssue({
        field: "code",
        message: "Введите 6 цифр из письма.",
      });
    const issue = passwordIssue(newPassword) ?? factorIssue(mode, secondFactor);
    if (issue) return command.setIssue(issue);
    const proof = { challengeId, code, newPassword };
    void command.run(
      () =>
        reset
          ? client.completePasswordReset(snapshot, {
              ...proof,
              ...(mode && { secondFactor }),
            })
          : client.completeSignup(snapshot, proof),
      () => {
        mailbox?.deliver(null);
        void navigate("/login", {
          replace: true,
          state: { completed: action },
        });
      },
      (error) => {
        if (
          reset &&
          !mode &&
          error.status === 401 &&
          error.code === "SECOND_FACTOR_REQUIRED"
        )
          setMode("totp");
        return operationIssue(error, "complete", mode);
      },
    );
  }

  return (
    <>
      {request && (
        <p role="status">
          {reset
            ? "Если для этого адреса доступно восстановление пароля, вы получите письмо с кодом и ссылкой."
            : "Если для этого адреса доступна регистрация, вы получите письмо с кодом и ссылкой."}
        </p>
      )}
      <h2>{reset ? "Сброс пароля" : "Завершение регистрации"}</h2>
      {expires && (
        <p>
          {expired
            ? "Срок действия кода истёк. Запросите новое письмо."
            : `Код действует до ${expires.toLocaleTimeString("ru-RU")} по вашему времени.`}
        </p>
      )}
      <div ref={command.container}>
        {!expired && (
          <form method="post" noValidate onSubmit={submit}>
            <fieldset disabled={command.busy}>
              <Field
                name="code"
                label="Код из письма"
                type="text"
                inputMode="numeric"
                ref={codeField}
                autoComplete="one-time-code"
                issue={command.issue}
              />
              <Field
                name="newPassword"
                label="Новый пароль"
                type="password"
                autoComplete="new-password"
                hint="От 15 до 128 символов. Пробелы учитываются."
                issue={command.issue}
              />
              {reset && (
                <>
                  <p className="hint">
                    Если включена двухфакторная аутентификация, сразу введите
                    второй фактор. На подтверждение даётся до пяти попыток.
                    Отправка без нужного кода тоже расходует попытку.
                  </p>
                  {mode ? (
                    <>
                      <FactorField
                        mode={mode}
                        change={(next) => {
                          command.setIssue(undefined);
                          setMode(next);
                        }}
                        issue={command.issue}
                      />
                      <button
                        type="button"
                        className="link"
                        onClick={() => {
                          command.setIssue(undefined);
                          setMode(null);
                        }}
                      >
                        Отменить ввод второго фактора
                      </button>
                    </>
                  ) : (
                    <button
                      type="button"
                      className="link"
                      onClick={() => setMode("totp")}
                    >
                      Ввести второй фактор
                    </button>
                  )}
                </>
              )}
              <Submit
                label={reset ? "Сбросить пароль" : "Завершить регистрацию"}
                remaining={command.remaining}
              />
            </fieldset>
          </form>
        )}
        <Alert issue={command.issue} />
        {request && (
          <button
            className="link"
            type="button"
            disabled={command.busy || command.resendRemaining > 0}
            onClick={() => {
              const { email } = request;
              void command.run(
                () =>
                  reset
                    ? client.startPasswordReset(snapshot, { email })
                    : client.startSignup(snapshot, { email }),
                (receipt) => mailbox?.deliver({ ...request, receipt }),
                (error) => ({
                  message: operationIssue(error, "start").message,
                }),
                true,
              );
            }}
          >
            Отправить письмо ещё раз
            {command.resendRemaining
              ? ` через ${command.resendRemaining} с`
              : ""}
          </button>
        )}
      </div>
      <Link to={reset ? "/forgot-password" : "/signup"}>
        {request ? "Указать другую почту" : "Запросить новое письмо"}
      </Link>
      <Link to="/login">Войти</Link>
    </>
  );
}
