import { useQuery } from "@tanstack/react-query";
import { client, forgetSession, login, signed } from "@/shared/api";
import { pendingMail, type Navigation } from "../model/screen";
import type { Action, Challenge } from "../model/verification";
import {
  Back,
  Email,
  factor,
  Form,
  Password,
  proof,
  useSeconds,
  value,
} from "./controls";

export function Login({
  nav,
  email,
}: {
  nav: Navigation;
  email?: string | undefined;
}) {
  const { go, receipt, pending } = nav;
  return (
    <>
      <h1>Вход в Ritoma</h1>
      <p className="intro">
        Впервые здесь?{" "}
        <button
          type="button"
          className="link"
          onClick={() => go({ name: "send", action: "signup" })}
        >
          Создать аккаунт
        </button>
      </p>
      <Form
        label="Войти"
        submit={async (data) => {
          const scope = await login({
            email: value(data, "email").trim(),
            password: value(data, "currentPassword"),
            deviceId: "Браузер · " + crypto.randomUUID().slice(0, 8),
            ...factor(data),
          });
          await nav.switchSession(scope, { name: "home" });
        }}
      >
        <Email email={email} />
        <Password login />
        <button
          type="button"
          className="link forgot"
          onClick={() => go({ name: "send", action: "reset" })}
        >
          Забыли пароль?
        </button>
      </Form>
      {pending && (
        <button
          className="outline"
          type="button"
          onClick={() => go({ name: "verify", challenge: pending })}
        >
          Ввести код из письма
        </button>
      )}
      {receipt && (
        <button
          className="link"
          type="button"
          onClick={() => go({ name: "status" })}
        >
          Проверить статус удаления
        </button>
      )}
      <button
        className="link help"
        type="button"
        onClick={() => go({ name: "help" })}
      >
        Не получается войти?
      </button>
    </>
  );
}

export function Help({ back }: { back: () => void }) {
  return (
    <>
      <Back onClick={back} />
      <h1>Помощь со входом</h1>
      <h2>Письма нет</h2>
      <p>
        Проверьте адрес и папку «Спам». Если запрашивали несколько писем,
        возьмите код из последнего.
      </p>
      <h2>Нет доступа к почте</h2>
      <p>
        Если помните пароль, войдите и смените адрес в настройках безопасности.
        Иначе начните с восстановления доступа у почтового провайдера.
      </p>
      <h2>Нет телефона</h2>
      <p>
        Вместо кода из приложения введите один из сохранённых резервных кодов.
        Если потеряны оба способа, восстановите доступ к приложению через его
        резервную копию. Смена пароля не отключает второй фактор.
      </p>
    </>
  );
}

const titles = {
  signup: "Создать аккаунт",
  reset: "Восстановить пароль",
  change: "Сменить почту",
};
type SendProps = {
  action: Action;
  email?: string | undefined;
  scope: string | undefined;
  nav: Navigation;
};

async function start(
  action: Action,
  email: string,
  data: FormData,
  scope?: string,
  locale = "ru",
) {
  const emailChallengeStart = { email, locale };
  if (action === "reset")
    return client().mail.startPasswordReset({ emailChallengeStart });
  if (action === "signup")
    return client().mail.startEmailSignup({ emailChallengeStart });
  if (!scope) throw new Error("Missing session");
  return signed(scope, (api) =>
    api.mail.startEmailChange({
      emailChangeStart: { ...emailChallengeStart, ...proof(data) },
    }),
  );
}

export function Compose({ action, email, nav, scope }: SendProps) {
  const policy = useQuery({
    queryKey: ["identity", "domains"],
    queryFn: ({ signal }) => client().access.getIdentityConfig({ signal }),
    enabled: action !== "reset",
    staleTime: 0,
    retry: false,
  });
  return (
    <>
      <Back onClick={() => nav.go({ name: "home" })} />
      <h1>{titles[action]}</h1>
      <p className="intro">
        {action === "change"
          ? "Подтвердите новый адрес. После смены почты нужно будет войти заново на всех устройствах."
          : "Откройте ссылку из письма на любом устройстве или введите код здесь."}
      </p>
      <Form
        label="Получить код"
        submit={async (data) => {
          const address =
            scope && action === "reset" && email
              ? email
              : value(data, "email").trim();
          const locale = value(data, "locale") === "en" ? "en" : "ru";
          const answer = await start(action, address, data, scope, locale);
          const challenge = {
            action,
            locale,
            email: address,
            challengeId: answer.challengeId,
            expiresAt: answer.expiresAt.getTime(),
            resendAt: Date.now() + 60000,
            ...(scope ? { scope } : {}),
          };
          await pendingMail.save(challenge);
          nav.go({ name: "verify", challenge });
        }}
      >
        {scope && action === "reset" ? (
          <p>
            Письмо отправим на <strong>{email}</strong>.
          </p>
        ) : (
          <Email email={email} change={action === "change"} />
        )}
        {action !== "reset" && policy.data?.russianDomainsOnly && (
          <small>Для нового адреса доступны только домены .ru и .рф.</small>
        )}
        {action === "change" && <Password />}
        <label>
          Язык письма
          <select
            name="locale"
            defaultValue={
              nav.pending?.action === action
                ? (nav.pending.locale ?? "ru")
                : "ru"
            }
          >
            <option value="ru">Русский</option>
            <option value="en">English</option>
          </select>
        </label>
      </Form>
      {action === "reset" && (
        <button
          type="button"
          className="link"
          onClick={() => nav.go({ name: "help" })}
        >
          Нет доступа к почте?
        </button>
      )}
      {action === "signup" && (
        <button
          type="button"
          className="link"
          onClick={() => nav.go({ name: "home", email })}
        >
          Уже есть аккаунт? Войти
        </button>
      )}
    </>
  );
}

function duration(seconds: number) {
  return Math.floor(seconds / 60) + " мин " + (seconds % 60) + " с";
}

export function Verify({
  challenge,
  scope,
  nav,
}: {
  challenge: Challenge;
  scope: string | undefined;
  nav: Navigation;
}) {
  const { email, code, action, challengeId, expiresAt } = challenge;
  const remaining = useSeconds(expiresAt);
  const wait = useSeconds(challenge.resendAt);
  const expired = expiresAt !== undefined && remaining === 0;
  const title = {
    signup: "Завершить регистрацию",
    change: "Подтвердить почту",
    reset: "Сменить пароль",
  }[action];
  const restart = () => nav.go({ name: "send", action, email });
  if (action === "change" && !scope)
    return (
      <>
        <h1>Изменение почты</h1>
        <p>Введите код из письма в том окне, где запросили смену почты.</p>
        <Back onClick={() => nav.go({ name: "home" })}>Ко входу</Back>
      </>
    );
  return (
    <>
      <Back onClick={() => nav.go({ name: "home", email })}>
        {scope ? "К аккаунту" : "Ко входу"}
      </Back>
      <h1>{title}</h1>
      {email ? (
        <p className="intro">
          Если запрос доступен для <strong>{email}</strong>, письмо скоро
          придёт. Код можно ввести здесь, даже если вы открыли письмо на
          телефоне.
        </p>
      ) : (
        <p className="intro">
          Код из письма уже подставлен. Продолжайте, только если сами запросили{" "}
          {action === "signup"
            ? "регистрацию"
            : action === "reset"
              ? "смену пароля"
              : "смену почты"}
          .
        </p>
      )}
      {expired ? (
        <p role="alert" className="feedback error">
          Срок действия кода истёк. Запросите ещё одно письмо.
        </p>
      ) : (
        <Form
          label={title}
          submit={async (data) => {
            const verification = { challengeId, code: value(data, "code") };
            const completion = {
              ...verification,
              newPassword: value(data, "newPassword"),
            };
            if (action === "change") {
              if (!scope) return;
              await signed(scope, (api) =>
                api.mail.completeEmailChange({
                  emailChangeCompletion: verification,
                }),
              );
              await forgetSession(scope);
            } else if (action === "signup")
              await client().mail.completeEmailSignup({
                emailSignupCompletion: completion,
              });
            else {
              await client().mail.completePasswordReset({
                passwordResetCompletion: { ...completion, ...factor(data) },
              });
              if (scope) await forgetSession(scope);
            }
            if ((await pendingMail.read())?.challengeId === challengeId)
              await pendingMail.clear();
            const notice =
              action === "change"
                ? "Адрес изменён. Войдите с новой почтой."
                : action === "signup"
                  ? "Аккаунт создан. Теперь можно войти."
                  : "Пароль изменён. Войдите с новым паролем.";
            await nav.switchSession(undefined, { name: "home", notice, email });
          }}
        >
          <label>
            Код из письма
            <input
              name="code"
              required
              type="text"
              inputMode="numeric"
              autoComplete="one-time-code"
              defaultValue={code}
              spellCheck={false}
              pattern="[0-9]{8}"
              maxLength={8}
              placeholder="8 цифр"
            />
            {expiresAt !== undefined && (
              <small>
                Код действует ещё {duration(remaining)}. Всего пять попыток.
              </small>
            )}
          </label>
          {action !== "change" && <Password create />}
        </Form>
      )}
      {email && action !== "change" ? (
        <Form
          secondary
          disabled={wait > 0}
          label={
            wait ? "Новое письмо через " + wait + " с" : "Отправить ещё раз"
          }
          submit={async (data) => {
            const locale = challenge.locale ?? "ru";
            const answer = await start(action, email, data, scope, locale);
            const replacement = {
              action,
              locale,
              email,
              challengeId: answer.challengeId,
              expiresAt: answer.expiresAt.getTime(),
              resendAt: Date.now() + 60000,
              ...(scope ? { scope } : {}),
            };
            await pendingMail.save(replacement);
            nav.go({ name: "verify", challenge: replacement });
          }}
        />
      ) : (
        <button
          type="button"
          className="link"
          disabled={wait > 0}
          onClick={restart}
        >
          {wait ? "Новое письмо через " + wait + " с" : "Запросить новый код"}
        </button>
      )}
      {email && !(scope && action === "reset") && (
        <button type="button" className="link" onClick={restart}>
          Исправить адрес
        </button>
      )}
      {action === "signup" && (
        <button
          type="button"
          className="link"
          onClick={() => nav.go({ name: "home", email })}
        >
          Уже есть аккаунт? Войти
        </button>
      )}
    </>
  );
}
