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
  onLogout,
  unresolved,
  report,
}: {
  session: Session;
  onLogout: () => void;
  unresolved: boolean;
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
      <LogoutForm session={session} onLogout={onLogout} />
      <AccountSettings
        session={session}
        account={data}
        unresolved={unresolved}
        report={report}
      />
    </>
  );
}

export function AccountPage() {
  const { status, formKey, writing, snapshot } = useSession();
  // Only the immediate transition to a guest may display the acceptance.
  // The marker retained by the BFF supports subsequent checks after reload.
  const [handoff, setHandoff] = useState<{
    key: number;
    result: AccountResult;
  }>();
  const [leaving, setLeaving] = useState(false);
  const [unresolvedKey, setUnresolvedKey] = useState<number>();
  if (
    handoff &&
    !writing &&
    status === "ready" &&
    (snapshot?.authenticated || handoff.key !== formKey)
  )
    setHandoff(undefined);
  const result = handoff?.key === formKey ? handoff.result : undefined;
  return (
    <main>
      <h1>Мой аккаунт</h1>
      <SessionGate>
        {(session) =>
          session.snapshot.authenticated ? (
            <Profile
              session={session}
              onLogout={() => setLeaving(true)}
              unresolved={unresolvedKey === formKey}
              report={(result) => {
                if (result === "unknown") setUnresolvedKey(formKey);
                setHandoff({ key: formKey + 1, result });
              }}
            />
          ) : result === "unknown" || typeof result === "object" ? (
            <>
              <DeletionStatus session={session} result={result} />
              <Link to="/login">Войти</Link>
            </>
          ) : (
            !leaving &&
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
