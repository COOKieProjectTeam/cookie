import { useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";
import {
  receiptOwnersFor,
  observeSession,
  retrySignOuts,
  savedScope,
} from "@/shared/api";
import type { Screen, Navigation, Draft } from "../model/screen";
import { pendingMail, sameRequest, isChangeFor } from "../model/pending-mail";
import { parseLink, type Challenge } from "../model/verification";
import { Compose, Help, Login, Verify } from "./access";
import { Personal } from "./personal";
import { DeletionStatus } from "./deletion";
import { StillLife, Wordmark } from "./illustration";
import "./account.css";

type State = {
  scope: string | undefined;
  receiptOwners: string[];
  pending: Challenge | undefined;
  screen: Screen;
};
async function browserState(
  scope: string | undefined,
  screen: Screen,
): Promise<State> {
  const [receiptOwners, item] = await Promise.all([
    receiptOwnersFor(scope),
    pendingMail.read(),
  ]);
  const pending =
    item?.scope === scope && item?.expiresAt && item.expiresAt > Date.now()
      ? item
      : undefined;
  if (item && !pending && item.expiresAt && item.expiresAt <= Date.now())
    await pendingMail.clearIf(item);
  return { scope, screen, pending, receiptOwners };
}

const expiredRequest: Screen = {
  name: "home",
  notice:
    "Запрос кода устарел. Откройте последний запрос или получите новый код.",
};

function readLink() {
  const link = parseLink(window.location.hash);
  if (window.location.hash)
    window.history.replaceState(
      window.history.state,
      "",
      window.location.pathname + window.location.search,
    );
  return link;
}
function welcome(
  link: ReturnType<typeof readLink>,
  scope: string | undefined,
  pending: Challenge | undefined,
): Screen {
  if (link === "invalid")
    return {
      name: "home",
      notice:
        "Ссылка неполная. Запросите новое письмо или введите код вручную.",
    };
  if (link === "legacy")
    return {
      name: "home",
      notice:
        "Откройте эту ссылку в приложении, где начали регистрацию, или запросите новый код здесь.",
    };
  if (
    link &&
    pending?.action === link.action &&
    pending.challengeId === link.challengeId
  )
    return { name: "verify", challenge: { ...pending, ...link } };
  if (link && scope)
    return {
      name: "home",
      notice:
        "Чтобы использовать ссылку для другого аккаунта, выйдите и откройте письмо снова.",
    };
  return link ? { name: "verify", challenge: link } : { name: "home" };
}
function Content({ state, nav }: { state: State; nav: Navigation }) {
  const { screen, scope } = state;
  if (screen.name === "send")
    return (
      <Compose
        nav={nav}
        action={screen.action}
        scope={scope}
        email={screen.email}
      />
    );
  if (screen.name === "verify")
    return <Verify nav={nav} scope={scope} challenge={screen.challenge} />;
  if (screen.name === "help")
    return <Help back={() => nav.go({ name: "home" })} />;
  if (screen.name === "status")
    return (
      <DeletionStatus
        key={screen.owner}
        nav={nav}
        scope={scope}
        owner={screen.owner}
        receipt={screen.receipt}
      />
    );
  if (scope) return <Personal nav={nav} screen={screen} scope={scope} />;
  return (
    <Login
      nav={nav}
      email={screen.name === "home" ? screen.email : undefined}
    />
  );
}

export function AccountPage() {
  const [state, setState] = useState<State>();
  const [draft, remember] = useState<Draft>();
  useEffect(() => {
    if (!draft) return;
    const timer = setTimeout(() => remember(undefined), 600000);
    return () => clearTimeout(timer);
  }, [draft]);
  const [unavailable, fail] = useState(false);
  const cache = useQueryClient();
  const main = useRef<HTMLElement>(null);
  const generation = useRef(0);
  const opened = useRef<ReturnType<typeof readLink>>(undefined);
  useEffect(() => {
    // Consume a fragment once, including React development effect replays.
    let active = true;
    opened.current ??= readLink();
    const sync = async (initial = false) => {
      try {
        const id = generation.current;
        const scope = await savedScope();
        const snapshot = await browserState(scope, { name: "home" });
        snapshot.screen = welcome(opened.current, scope, snapshot.pending);
        if (!active || id !== generation.current) return;
        if (initial) opened.current = undefined;
        setState((previous) => {
          if (initial || !previous || previous.scope !== scope) return snapshot;
          const { screen } = previous;
          if (
            screen.name === "status" &&
            !snapshot.receiptOwners.includes(screen.owner)
          )
            return { ...snapshot, screen: { name: "home" } };
          if (
            screen.name === "verify" &&
            screen.challenge.action === "change" &&
            !sameRequest(snapshot.pending, screen.challenge)
          )
            return { ...snapshot, screen: expiredRequest };
          return { ...snapshot, screen };
        });
      } catch {
        fail(true);
      }
    };
    const resume = () => {
      void sync();
    };
    const invalidate = () => {
      generation.current++;
    };
    const loadLink = () => {
      invalidate();
      opened.current = readLink();
      void sync(true);
    };
    const retry = () => {
      void retrySignOuts().catch(() => undefined);
    };
    const stop = observeSession(resume);
    window.addEventListener("hashchange", loadLink);
    window.addEventListener("online", retry);
    void sync(true);
    retry();
    return () => {
      active = false;
      invalidate();
      window.removeEventListener("hashchange", loadLink);
      window.removeEventListener("online", retry);
      stop();
    };
  }, []);
  const scope = state?.scope;
  useEffect(
    () => () => {
      cache.clear();
    },
    [cache, scope],
  );
  const screen = state?.screen;
  useEffect(() => {
    if (screen?.name !== "home" || !screen.signingOut) return;
    void retrySignOuts()
      .catch(() => false)
      .then((done) => {
        setState((previous) =>
          previous?.screen === screen
            ? {
                ...previous,
                screen: {
                  name: "home",
                  notice: done
                    ? "Вы вышли из аккаунта."
                    : "Вы вышли на этом устройстве. Серверный сеанс ещё может быть активен. Повторим запрос при подключении.",
                },
              }
            : previous,
        );
      });
  }, [screen]);
  useEffect(() => {
    if (screen) main.current?.focus();
  }, [screen]);
  const nav: Navigation = {
    draft,
    remember,
    receiptOwners: state?.receiptOwners ?? [],
    pending: state?.pending,
    go: (screen) => {
      generation.current++;
      setState((previous) =>
        previous && previous.scope === scope
          ? {
              ...previous,
              screen,
              pending:
                screen.name === "verify" && screen.challenge.email
                  ? screen.challenge
                  : previous.pending,
            }
          : previous,
      );
    },
    verifyAfter: async (action, request) => {
      const id = generation.current;
      const current = () => id === generation.current;
      const reservation = await pendingMail.begin(action, scope, current);
      if (!reservation || !current()) return;
      const challenge = await request();
      const saved = await pendingMail.finish(reservation, challenge, current);
      if (!current()) return;
      if (saved) nav.go({ name: "verify", challenge });
      else await nav.switchSession(scope, expiredRequest);
    },
    invalidateEmailChange: (owner) => {
      setState((previous) =>
        previous && isChangeFor(previous.pending, owner)
          ? { ...previous, pending: undefined }
          : previous,
      );
    },
    switchSession: async (next, screen) => {
      if (!next) remember(undefined);
      const id = ++generation.current;
      const nextState = await browserState(next, screen);
      if (id === generation.current && (await savedScope()) === next)
        setState(nextState);
    },
  };
  return (
    <div className="ritoma">
      <div className="paper">
        <header>
          <Wordmark />
        </header>
        <main ref={main} tabIndex={-1}>
          {unavailable ? (
            <>
              <h1>Не удалось открыть хранилище</h1>
              <p>
                Разрешите хранение данных сайта в браузере и перезагрузите
                страницу.
              </p>
            </>
          ) : state && screen ? (
            <section
              key={
                (scope ?? "guest") +
                screen.name +
                (screen.name === "verify" ? screen.challenge.challengeId : "")
              }
            >
              {screen.name === "home" && screen.notice && (
                <p role="status" className="feedback">
                  {screen.notice}
                </p>
              )}
              {screen.name === "home" && !scope && draft && (
                <p className="feedback" role="status">
                  Сеанс завершён. Войдите в тот же аккаунт в течение 10 минут,
                  чтобы продолжить анкету в этой вкладке.
                </p>
              )}
              <Content state={state} nav={nav} />
            </section>
          ) : (
            <p role="status">Открываем Ritoma…</p>
          )}
          <noscript>Для входа включите JavaScript в браузере.</noscript>
        </main>
      </div>
      <StillLife />
    </div>
  );
}
