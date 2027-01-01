import { Navigate, useLocation } from "react-router";
import { LogoutForm } from "@/features/auth";
import { AccountEmail } from "@/entities/account";
import {
  ReadError,
  SessionGate,
  useSession,
  useSessionQuery,
  type Session,
} from "@/entities/session";

function Profile({ session }: { session: Session }) {
  const { data, error, retry } = useSessionQuery(
    session,
    "account",
    (client, snapshot) => client.account(snapshot),
  );
  const { state } = useLocation();
  return (
    <>
      {state?.completed === "reset" && (
        <p role="status">
          Пароль изменён. Чтобы войти с новым паролем, выйдите из текущего
          аккаунта или используйте другой браузер.
        </p>
      )}
      {error ? (
        <ReadError error={error} retry={retry} subject="аккаунт" />
      ) : data ? (
        <AccountEmail account={data} />
      ) : (
        <p role="status">Загружаем аккаунт…</p>
      )}
      <LogoutForm session={session} />
    </>
  );
}

export function AccountPage() {
  const { status } = useSession();
  return (
    <main>
      <h1>Мой аккаунт</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated ? (
            <Profile session={session} />
          ) : (
            status === "ready" && <Navigate to="/login" replace />
          )
        }
      </SessionGate>
    </main>
  );
}
