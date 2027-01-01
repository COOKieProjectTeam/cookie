import { useState } from "react";
import { Link, Navigate, useLocation } from "react-router";
import {
  AccountSettings,
  DeletionStatus,
  LogoutForm,
  type AccountResult,
} from "@/features/auth";
import { AccountEmail } from "@/entities/account";
import {
  ReadError,
  SessionGate,
  useSession,
  useSessionQuery,
  type Session,
} from "@/entities/session";

function Profile({
  session,
  report,
}: {
  session: Session;
  report: (result: AccountResult) => void;
}) {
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
      <AccountSettings
        session={session}
        factor={data?.twoFactorEnabled}
        report={report}
      />
    </>
  );
}

export function AccountPage() {
  const { status, formKey } = useSession();
  // Only the immediate transition to a guest may display the acceptance.
  // The marker retained by the BFF supports subsequent checks after reload.
  const [handoff, setHandoff] = useState<{
    key: number;
    result: AccountResult;
  }>();
  const result = handoff?.key === formKey ? handoff.result : undefined;
  return (
    <main>
      <h1>Мой аккаунт</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated ? (
            <Profile
              session={session}
              report={(result) => setHandoff({ key: formKey + 1, result })}
            />
          ) : result && result !== "email" && result !== "password" ? (
            <>
              <DeletionStatus session={session} result={result} />
              <Link to="/login">Войти</Link>
            </>
          ) : (
            status === "ready" && (
              <Navigate
                to="/login"
                replace
                state={result ? { completed: result } : null}
              />
            )
          )
        }
      </SessionGate>
    </main>
  );
}
