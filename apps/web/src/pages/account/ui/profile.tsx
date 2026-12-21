import { useQuery } from "@tanstack/react-query";
import { useRef, useState } from "react";
import { signed, type Profile } from "@/shared/api";
import { Form, Loading, value } from "./controls";
import { Onboarding } from "./onboarding";
import type { Navigation } from "../model/screen";

function EditProfile({
  profile,
  scope,
  reload,
}: {
  scope: string;
  profile: Profile;
  reload: () => void;
}) {
  const pending = useRef<{ body: string; key: string } | undefined>(undefined);
  const [notice, setNotice] = useState("");
  return (
    <>
      <Form
        label="Сохранить настройки"
        submit={async (data) => {
          const locale =
            value(data, "locale") === "ru" ? ("ru" as const) : ("en" as const);
          const timezone = value(data, "timezone").trim();
          const profilePatch = {
            version: profile.version,
            ...(locale !== profile.locale ? { locale } : {}),
            ...(timezone !== profile.timezone ? { timezone } : {}),
          };
          let message = "Настройки сохранены.";
          if (locale !== profile.locale || timezone !== profile.timezone) {
            const body = JSON.stringify(profilePatch);
            const idempotencyKey =
              pending.current?.body === body
                ? pending.current.key
                : crypto.randomUUID();
            pending.current = { body, key: idempotencyKey };
            await signed(scope, (api) =>
              api.profile.updateProfile({ idempotencyKey, profilePatch }),
            );
            pending.current = undefined;
          }
          if (data.has("notifications")) {
            try {
              await signed(scope, (api) =>
                api.reminders.updateNotificationSettings({
                  notificationSettingsPatch: { timezone, locale },
                }),
              );
            } catch {
              message =
                "Настройки профиля сохранены. Напоминания обновить не удалось. Попробуйте сохранить их ещё раз.";
            }
          }
          setNotice(message);
          reload();
        }}
      >
        <label>
          Язык профиля
          <select
            key={profile.locale}
            name="locale"
            defaultValue={profile.locale}
          >
            <option value="ru">Русский</option>
            <option value="en">English</option>
          </select>
        </label>
        <label>
          Часовой пояс
          <input
            name="timezone"
            required
            defaultValue={profile.timezone}
            list="zones"
            autoComplete="off"
          />
          <datalist id="zones">
            {Intl.supportedValuesOf("timeZone").map((zone) => (
              <option key={zone} value={zone} />
            ))}
          </datalist>
          <small>Например, Europe/Moscow</small>
        </label>
        <label className="check">
          <input type="checkbox" name="notifications" />
          Применить язык и часовой пояс к напоминаниям
        </label>
      </Form>
      {notice && (
        <p className="feedback" role="status">
          {notice}
        </p>
      )}
    </>
  );
}

export function Preferences({
  scope,
  nav,
}: {
  scope: string;
  nav: Navigation;
}) {
  const profile = useQuery({
    queryKey: ["profile", scope],
    retry: false,
    queryFn: ({ signal }) =>
      signed(scope, (api) => api.profile.getProfile({ signal }), true),
    refetchOnWindowFocus: false,
  });
  return (
    <>
      <h1>Профиль</h1>
      {profile.isError || !profile.data ? (
        <Loading error={profile.error} retry={() => profile.refetch()} />
      ) : (
        <>
          <Onboarding scope={scope} profile={profile.data} nav={nav} />
          <EditProfile
            profile={profile.data}
            scope={scope}
            reload={() => profile.refetch()}
          />
        </>
      )}
    </>
  );
}
