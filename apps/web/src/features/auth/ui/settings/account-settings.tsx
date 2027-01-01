import { useState } from "react";
import { EmailSettings, PasswordSettings } from "./credentials";
import { DeletionSettings, type DeletionResult } from "./deletion";
import { FactorSettings } from "./factor";
import { LocaleSettings } from "./locale";
import type { SettingsProps } from "./protected-form";
import { SessionSettings } from "./sessions";

const sections = {
  locale: "Язык",
  email: "Почта",
  password: "Пароль",
  sessions: "Устройства и сеансы",
  factor: "Двухфакторная аутентификация",
  delete: "Удаление аккаунта",
};

export type AccountResult = DeletionResult | "email" | "password";

export function AccountSettings({
  report,
  ...props
}: SettingsProps & {
  report: (result: AccountResult) => void;
}) {
  const [active, select] = useState<keyof typeof sections>();
  return (
    <div hidden={props.factor === undefined}>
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
          {active === "locale" && <LocaleSettings session={props.session} />}
          {active === "email" && (
            <EmailSettings {...props} completed={() => report("email")} />
          )}
          {active === "password" && (
            <PasswordSettings {...props} completed={() => report("password")} />
          )}
          {active === "sessions" && <SessionSettings {...props} />}
          {active === "factor" && <FactorSettings {...props} />}
          {active === "delete" && (
            <DeletionSettings {...props} report={report} />
          )}
        </section>
      )}
    </div>
  );
}
