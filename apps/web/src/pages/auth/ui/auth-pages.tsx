import { Link, Navigate, useLocation } from "react-router";
import {
  DeletionStatus,
  LoginForm,
  RequestLetter,
  SignupWhileActive,
  VerifyLetter,
} from "@/features/auth";
import {
  ReadError,
  SessionGate,
  useSession,
  useSessionQuery,
  type Session,
} from "@/entities/session";

export function LoginPage() {
  const { state } = useLocation();
  const { status } = useSession();
  return (
    <main>
      <h1>Вход</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated ? (
            status === "ready" && (
              <Navigate
                replace
                to="/account"
                state={
                  state?.completed === "reset" ? { completed: "reset" } : null
                }
              />
            )
          ) : (
            <>
              {state?.completed === "signup" && (
                <p role="status">Регистрация завершена. Войдите в аккаунт.</p>
              )}
              {state?.completed === "reset" && (
                <p role="status">
                  Пароль изменён. Войдите с новым паролем. Если включена
                  двухфакторная аутентификация, используйте следующий код
                  приложения или другой резервный код.
                </p>
              )}
              {state?.completed === "email" && (
                <p role="status">Почта изменена. Войдите с новым адресом.</p>
              )}
              {state?.completed === "password" && (
                <p role="status">Пароль изменён. Войдите с новым паролем.</p>
              )}
              {state?.completed === "password-unknown" && (
                <p role="alert">
                  Результат смены пароля неизвестен. Попробуйте войти с новым
                  паролем.
                </p>
              )}
              {state?.completed === "email-unknown" && (
                <p role="alert">
                  Результат смены почты неизвестен. Попробуйте войти с новым
                  адресом.
                </p>
              )}
              <LoginForm session={session} />
              <DeletionStatus session={session} />
            </>
          )
        }
      </SessionGate>
      <Link to="/forgot-password">Забыли пароль?</Link>
      <Link to="/signup">Зарегистрироваться</Link>
    </main>
  );
}

function Signup({ session }: { session: Session }) {
  const { data, error, retry } = useSessionQuery(
    session,
    "config",
    (client, snapshot) => client.config(snapshot),
    "public",
  );
  if (error)
    return (
      <ReadError error={error} retry={retry} subject="правила регистрации" />
    );
  if (!data) return <p role="status">Загружаем правила регистрации…</p>;
  return (
    <RequestLetter
      session={session}
      action="signup"
      restricted={data.russianDomainsOnly}
    />
  );
}

export function SignupPage() {
  return (
    <main>
      <h1>Регистрация</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated ? (
            <SignupWhileActive session={session} />
          ) : (
            <Signup session={session} />
          )
        }
      </SessionGate>
      <Link to="/login">Войти</Link>
    </main>
  );
}

export function ForgotPasswordPage() {
  return (
    <main>
      <h1>Восстановление пароля</h1>
      <SessionGate>
        {(session) => <RequestLetter session={session} action="reset" />}
      </SessionGate>
      <Link to="/login">Вернуться ко входу</Link>
    </main>
  );
}

export function VerifyEmailPage() {
  return (
    <main>
      <h1>Подтверждение почты</h1>
      <SessionGate>
        {(session) => <VerifyLetter session={session} />}
      </SessionGate>
    </main>
  );
}
