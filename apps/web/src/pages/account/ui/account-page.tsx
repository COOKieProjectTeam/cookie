import { useEffect, useRef } from "react";
import { useLocation, useNavigate } from "react-router";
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
    </>
  );
}

export function AccountPage() {
  const { status, snapshot } = useSession();
  const navigate = useNavigate();
  const leaving = useRef(false);
  useEffect(() => {
    // Explicit logout already navigates home. Only redirect other guests.
    if (status === "ready" && !snapshot?.authenticated && !leaving.current)
      void navigate("/login", { replace: true });
  }, [status, snapshot, navigate]);
  return (
    <main>
      <h1>Мой аккаунт</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated && (
            <>
              <Profile session={session} />
              <LogoutForm
                session={session}
                onLogout={() => {
                  leaving.current = true;
                }}
              />
            </>
          )
        }
      </SessionGate>
    </main>
  );
}
