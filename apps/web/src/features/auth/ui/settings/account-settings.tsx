import { useState } from "react";
import type { Account } from "@/entities/account";
import { useSession, type Session } from "@/entities/session";
import { EmailSettings, PasswordSettings } from "./credentials";
import { DeletionSettings, type DeletionResult } from "./deletion";
import { FactorSettings } from "./factor";
import { LocaleSettings } from "./locale";
import { SessionSettings } from "./sessions";

const sections = {
  locale: "Язык",
  email: "Почта",
  password: "Пароль",
  sessions: "Устройства и сеансы",
  factor: "Двухфакторная аутентификация",
  delete: "Удаление аккаунта",
};

export type AccountResult =
  DeletionResult | "email" | "password" | "email-unknown" | "password-unknown";

export function AccountSettings({
  account,
  session,
  unresolved,
  report,
}: {
  account: Account | undefined;
  session: Session;
  unresolved: boolean;
  report: (result: AccountResult) => void;
}) {
  const props = { session, factor: account?.twoFactorEnabled };
  const { writing, externalChanges } = useSession();
  const [active, select] = useState<keyof typeof sections>();
  return (
    <div hidden={!account}>
      <h2>Настройки аккаунта</h2>
      <div
        role="group"
        aria-label="Разделы настроек"
        className="settings-actions"
      >
        {Object.entries(sections).map(([key, title]) => (
          <button
            key={key}
            type="button"
            disabled={writing}
            aria-pressed={key === active}
            onClick={() =>
              select(
                key === active ? undefined : (key as keyof typeof sections),
              )
            }
          >
            {title}
          </button>
        ))}
      </div>
      {active && (
        <section aria-labelledby="setting-title">
          <h2 id="setting-title">{sections[active]}</h2>
          {active === "locale" && <LocaleSettings {...props} />}
          {active === "email" && (
            <EmailSettings
              {...props}
              completed={() => report("email")}
              onUnknown={() => report("email-unknown")}
            />
          )}
          {active === "password" && (
            <PasswordSettings
              {...props}
              completed={() => report("password")}
              onUnknown={() => report("password-unknown")}
            />
          )}
          {active === "sessions" && <SessionSettings {...props} />}
          {active === "factor" && (
            <FactorSettings key={externalChanges} {...props} />
          )}
          {active === "delete" && (
            <DeletionSettings
              {...props}
              unresolved={unresolved}
              report={report}
            />
          )}
        </section>
      )}
    </div>
  );
}
