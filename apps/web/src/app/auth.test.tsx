import { StrictMode } from "react";
import { MemoryRouter, Route, Routes } from "react-router";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, expect, test, vi } from "vitest";
import { SessionContext } from "@/entities/session";
import { MailContext } from "@/features/auth";
import { startBrowser } from "./browser";
import Root from "./root";
import HomePage from "./index-route";
import LoginPage from "./login-route";
import SignupPage from "./signup-route";
import ForgotPasswordPage from "./forgot-password-route";
import VerifyEmailPage from "./verify-email-route";
import AccountPage from "./account-route";

const guest = { authenticated: false, csrfToken: "a".repeat(43) };
const active = { authenticated: true, csrfToken: "b".repeat(43) };
const email = "test@example.ru";
const password = "  new synthetic password  ";
const challengeId = "631522d3-be36-4af4-8121-8a7dbdcff8fd";
const link = (action: string) =>
  `/verify-email#action=${action}&challengeId=${challengeId}&code=012345`;
const accepted = (id = challengeId, ttl = 900) =>
  Response.json(
    {
      challengeId: id,
      expiresAt: new Date(Date.now() + ttl * 1000),
    },
    { status: 202 },
  );
const denied = (status: number, code: string, delay = 1) =>
  Response.json(
    { code },
    { status, headers: { "Retry-After": String(delay) } },
  );
const success = () => new Response(null, { status: 204 });
const factorRequired = () => denied(401, "SECOND_FACTOR_REQUIRED");

let browser: ReturnType<typeof startBrowser> | undefined;
afterEach(() => {
  cleanup();
  browser?.close();
  browser = undefined;
  vi.useRealTimers();
  vi.unstubAllGlobals();
  history.replaceState(null, "", "/");
});

// Exercise the generated transport, coordinator invalidations and UI together.
// Only the network and cross-tab browser APIs are synthetic.
function open(path: string, snapshot = guest) {
  history.replaceState({ idx: 3 }, "", path);
  const close = vi.fn();
  let broadcast = () => {};
  vi.stubGlobal(
    "BroadcastChannel",
    class {
      onmessage?: () => void;
      constructor() {
        broadcast = () => this.onmessage?.();
      }
      postMessage() {}
      close = close;
    },
  );
  vi.stubGlobal("navigator", {
    ...navigator,
    locks: { request: (_name: string, work: () => Promise<unknown>) => work() },
  });
  const api = {
    read: vi.fn<() => Response | Promise<Response>>(() =>
      Response.json(snapshot),
    ),
    config: vi.fn(() => Response.json({ russianDomainsOnly: true })),
    account: vi.fn<() => Response | Promise<Response>>(() =>
      Response.json({ id: challengeId, email, twoFactorEnabled: false }),
    ),
    post: vi.fn<(url: string, body: unknown) => Response | Promise<Response>>(
      () => success(),
    ),
  };
  vi.stubGlobal("fetch", async (url: string, init: RequestInit) => {
    if (init.method === "POST")
      return api.post(url, init.body ? JSON.parse(String(init.body)) : null);
    if (url === "/api/session") return api.read();
    if (url === "/api/auth/config") return api.config();
    if (url === "/api/account") return api.account();
    throw new Error("Unexpected route");
  });
  browser = startBrowser();
  render(
    <StrictMode>
      <SessionContext.Provider value={browser.store}>
        <MailContext.Provider value={browser.mailbox}>
          <MemoryRouter initialEntries={[location.pathname]}>
            <Routes>
              <Route Component={Root}>
                <Route index Component={HomePage} />
                <Route path="login" Component={LoginPage} />
                <Route path="signup" Component={SignupPage} />
                <Route path="forgot-password" Component={ForgotPasswordPage} />
                <Route path="verify-email" Component={VerifyEmailPage} />
                <Route path="account" Component={AccountPage} />
              </Route>
            </Routes>
          </MemoryRouter>
        </MailContext.Provider>
      </SessionContext.Provider>
    </StrictMode>,
  );
  return {
    ...api,
    close,
    invalidate: () => act(() => broadcast()),
    store: browser.store,
  };
}

const field = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const fill = (label: string, value: string) =>
  fireEvent.change(field(label), { target: { value } });
const press = (name: string | RegExp) =>
  fireEvent.click(screen.getByRole("button", { name }));

test("signup keeps a 202 through self-invalidation, accepts IDN and leading zeros, requires separate login", async () => {
  const { post } = open("/signup");
  await screen.findByText(/Для регистрации нужна/);
  fill("Электронная почта", "test@example.com");
  press("Получить код");
  expect(document.activeElement).toBe(field("Электронная почта"));
  expect(post).not.toHaveBeenCalled();
  fill("Электронная почта", "test@пример.рф");
  post.mockImplementationOnce(() => accepted());
  press("Получить код");
  await screen.findByText(/Если для этого адреса доступна регистрация/);
  expect(post.mock.calls).toEqual([
    ["/api/signup/start", { email: "test@пример.рф" }],
  ]);
  fill("Код из письма", "012345");
  fill("Новый пароль", "short");
  press("Завершить регистрацию");
  expect(document.activeElement).toBe(field("Новый пароль"));
  expect(post).toHaveBeenCalledTimes(1);
  fill("Новый пароль", password);
  press("Завершить регистрацию");
  await screen.findByText(/Регистрация завершена/);
  expect(post).toHaveBeenCalledTimes(2);
  expect(post).toHaveBeenLastCalledWith("/api/signup/complete", {
    challengeId,
    code: "012345",
    newPassword: password,
  });
  expect(field("Пароль").value).toBe("");
});

test.each(["totp", "recovery"])(
  "401 keeps original login for explicit %s, then loads account",
  async (mode) => {
    const { post, read } = open("/login");
    await screen.findByLabelText("Пароль");
    fill("Электронная почта", "user@example.net");
    fill("Пароль", "old");
    post.mockImplementationOnce(factorRequired);
    const form = field("Пароль").form!;
    act(() => {
      fireEvent.submit(form);
      fireEvent.submit(form);
    });
    await screen.findByLabelText("Код из приложения");
    expect(field("Пароль").value).toBe("old");
    expect(post).toHaveBeenCalledTimes(1);
    const recovery = mode === "recovery";
    const secondFactor = recovery ? "a".repeat(32) : "001234";
    if (recovery) press("Использовать резервный код");
    fill(recovery ? "Резервный код" : "Код из приложения", secondFactor);
    post.mockImplementationOnce(() => {
      read.mockImplementation(() => Response.json(active));
      return Response.json(active);
    });
    press("Войти");
    await screen.findByText(email);
    expect(post).toHaveBeenCalledTimes(2);
    expect(post).toHaveBeenLastCalledWith("/api/login", {
      email: "user@example.net",
      password: "old",
      secondFactor,
    });
  },
);

test("reset link clears URL before rendering, keeps challenge through 401, never logs in", async () => {
  const { post } = open(link("reset"));
  expect(location.hash).toBe("");
  expect(history.state).toEqual({ idx: 3 });
  await screen.findByLabelText("Новый пароль");
  expect(field("Код из письма").value).toBe("012345");
  expect(field("Код из письма").hasAttribute("value")).toBe(false);
  expect(post).not.toHaveBeenCalled();
  post.mockImplementationOnce(factorRequired);
  fill("Новый пароль", password);
  press("Сбросить пароль");
  await screen.findByLabelText("Код из приложения");
  expect(post).toHaveBeenCalledTimes(1);
  press("Использовать резервный код");
  expect(document.activeElement).toBe(field("Резервный код"));
  const secondFactor = "e".repeat(32);
  fill("Резервный код", secondFactor);
  press("Сбросить пароль");
  await screen.findByText(/Пароль изменён/);
  expect(post.mock.calls).toEqual([
    [
      "/api/password/reset/complete",
      { challengeId, code: "012345", newPassword: password },
    ],
    [
      "/api/password/reset/complete",
      { challengeId, code: "012345", newPassword: password, secondFactor },
    ],
  ]);
});

test("manual reset can include TOTP immediately, even for an unrestricted domain", async () => {
  const { post, config } = open("/forgot-password");
  await screen.findByLabelText("Электронная почта");
  fill("Электронная почта", "example@test.net");
  post.mockImplementationOnce(() => accepted());
  press("Получить код");
  await screen.findByText(/доступно восстановление пароля/);
  expect(config).not.toHaveBeenCalled();
  fill("Код из письма", "000012");
  fill("Новый пароль", password);
  press("Ввести второй фактор");
  expect(document.activeElement).toBe(field("Код из приложения"));
  fill("Код из приложения", "1234");
  press("Сбросить пароль");
  expect(post).toHaveBeenCalledTimes(1);
  fill("Код из приложения", "123456");
  press("Сбросить пароль");
  await screen.findByText(/Пароль изменён/);
  expect(post.mock.calls).toEqual([
    ["/api/password/reset/start", { email: "example@test.net" }],
    [
      "/api/password/reset/complete",
      {
        challengeId,
        code: "000012",
        newPassword: password,
        secondFactor: "123456",
      },
    ],
  ]);
});

test("resend obeys its own cooldown, preserves on refusal and replaces only on 202", async () => {
  const { post } = open("/forgot-password");
  await screen.findByLabelText("Электронная почта");
  fill("Электронная почта", email);
  post.mockImplementationOnce(() => accepted());
  press("Получить код");
  await screen.findByText(/доступно восстановление пароля/);
  fill("Код из письма", "001234");
  fill("Новый пароль", password);
  vi.useFakeTimers();
  post.mockImplementationOnce(() => denied(429, "RATE_LIMITED", 3));
  await act(async () => {
    press(/Отправить письмо ещё раз/);
  });
  expect(post).toHaveBeenCalledTimes(2);
  expect(field("Код из письма").value).toBe("001234");
  expect(field("Новый пароль").value).toBe(password);
  expect(
    screen.getByRole<HTMLButtonElement>("button", { name: "Сбросить пароль" })
      .disabled,
  ).toBe(false);
  press(/Отправить письмо ещё раз через/);
  expect(post).toHaveBeenCalledTimes(2);
  await act(() => vi.advanceTimersByTimeAsync(3100));
  const nextId = "d31522d3-be36-4af4-8121-8a7dbdcff8fd";
  post.mockImplementationOnce(() => accepted(nextId));
  await act(async () => {
    press("Отправить письмо ещё раз");
  });
  expect(field("Код из письма").value).toBe("");
  expect(field("Новый пароль").value).toBe("");
  expect(post).toHaveBeenNthCalledWith(3, "/api/password/reset/start", {
    email,
  });
  fill("Код из письма", "002345");
  fill("Новый пароль", password);
  await act(async () => {
    press("Сбросить пароль");
  });
  expect(post).toHaveBeenCalledTimes(4);
  expect(post).toHaveBeenLastCalledWith("/api/password/reset/complete", {
    challengeId: nextId,
    code: "002345",
    newPassword: password,
  });
});

test("manual verification expires at the receipt deadline", async () => {
  const { post } = open("/forgot-password");
  await screen.findByLabelText("Электронная почта");
  fill("Электронная почта", email);
  vi.useFakeTimers();
  post.mockImplementationOnce(() => accepted(challengeId, 2));
  await act(async () => {
    press("Получить код");
  });
  expect(field("Код из письма")).toBeTruthy();
  await act(() => vi.advanceTimersByTimeAsync(2100));
  expect(screen.getByText(/Срок действия кода истёк/)).toBeTruthy();
  expect(screen.queryByLabelText("Код из письма")).toBeNull();
  expect(post).toHaveBeenCalledTimes(1);
});

test("new link in the same document replaces all fields and ignores malformed data", async () => {
  const { post } = open(link("signup"));
  await screen.findByLabelText("Новый пароль");
  fill("Новый пароль", password);
  function visit(path: string) {
    history.replaceState({ idx: 4 }, "", path);
    fireEvent(window, new Event("hashchange"));
    expect(location.hash).toBe("");
  }
  visit(link("reset").replace("012345", "123456"));
  expect(field("Код из письма").value).toBe("123456");
  expect(field("Новый пароль").value).toBe("");
  expect(screen.getByText("Сброс пароля")).toBeTruthy();
  visit(link("signup") + "&code=000000");
  expect(screen.getByText(/Не удалось прочитать ссылку/)).toBeTruthy();
  expect(screen.queryByLabelText("Новый пароль")).toBeNull();
  expect(post).not.toHaveBeenCalled();
});

test("verification without a fragment or receipt offers a fresh start", async () => {
  const { post } = open("/verify-email");
  await screen.findByText(/Нет данных для подтверждения/);
  expect(screen.queryByLabelText("Новый пароль")).toBeNull();
  expect(post).not.toHaveBeenCalled();
});

test("a signup link does not replace an active session", async () => {
  const { post } = open(link("signup"), active);
  await screen.findByText(/используйте другой браузер/);
  expect(screen.getByRole("button", { name: "Выйти" })).toBeTruthy();
  expect(screen.queryByLabelText("Код из письма")).toBeNull();
  expect(post).not.toHaveBeenCalled();
});

test("a reset link does not sign out an unrelated account", async () => {
  const { post } = open(link("reset"), active);
  await screen.findByLabelText("Новый пароль");
  fill("Новый пароль", password);
  press("Сбросить пароль");
  await screen.findByText(email);
  expect(screen.getByText(/Пароль изменён/)).toBeTruthy();
  expect(post).toHaveBeenCalledTimes(1);
  expect(post).toHaveBeenCalledWith("/api/password/reset/complete", {
    challengeId,
    code: "012345",
    newPassword: password,
  });
});

test("losing a start response offers the letter without replaying on reconnect", async () => {
  const { post } = open("/forgot-password");
  await screen.findByLabelText("Электронная почта");
  fill("Электронная почта", email);
  post.mockRejectedValueOnce(new Error("synthetic transport detail"));
  press("Получить код");
  await screen.findByText(/Проверьте почту и откройте ссылку/);
  fireEvent(window, new Event("online"));
  expect(screen.queryByText(/synthetic transport detail/)).toBeNull();
  expect(post).toHaveBeenCalledTimes(1);
});

test("a lost completion response cannot become success from a session read", async () => {
  const { post } = open(link("signup"));
  await screen.findByLabelText("Новый пароль");
  fill("Новый пароль", password);
  post.mockRejectedValueOnce(new Error("cancelled"));
  press("Завершить регистрацию");
  await screen.findByText(/Попробуйте войти с новым паролем/);
  expect(screen.queryByText(/Регистрация завершена/)).toBeNull();
  expect(post).toHaveBeenCalledTimes(1);
});

test("losing login response reconciles to the actual profile without replay", async () => {
  const { post, read } = open("/login");
  await screen.findByLabelText("Пароль");
  fill("Электронная почта", email);
  fill("Пароль", password);
  post.mockImplementationOnce(() => {
    read.mockImplementation(() => Response.json(active));
    throw new Error("cancelled");
  });
  press("Войти");
  await screen.findByText(email);
  expect(post).toHaveBeenCalledTimes(1);
});

test("a changed anonymous proof clears login fields and blocks stale submission", async () => {
  const { read, post } = open("/account");
  await screen.findByLabelText("Пароль");
  fill("Электронная почта", email);
  fill("Пароль", password);
  read.mockImplementation(() =>
    Response.json({ ...guest, csrfToken: "c".repeat(43) }),
  );
  press("Войти");
  await screen.findByText(/Сессия изменилась/);
  await waitFor(() => expect(field("Пароль").value).toBe(""));
  expect(field("Электронная почта").value).toBe("");
  expect(post).not.toHaveBeenCalled();
});

test("a late profile cannot re-populate the cache after an authenticated A to B switch", async () => {
  const { read, account, invalidate, store, post } = open("/account", active);
  await screen.findByText(email);
  let resolve!: (response: Response) => void;
  const late = new Promise<Response>((done) => {
    resolve = done;
  });
  account.mockImplementationOnce(() => late);
  invalidate();
  expect(screen.queryByText(email)).toBeNull();
  await waitFor(() => expect(account).toHaveBeenCalledTimes(2));
  read.mockImplementation(() =>
    Response.json({ ...active, csrfToken: "c".repeat(43) }),
  );
  const secondEmail = "second@example.ru";
  account.mockImplementation(() =>
    Response.json({
      id: challengeId,
      email: secondEmail,
      twoFactorEnabled: false,
    }),
  );
  invalidate();
  await screen.findByText(secondEmail);
  await act(async () => {
    resolve(Response.json({ id: challengeId, email, twoFactorEnabled: true }));
  });
  expect(screen.queryByText(email)).toBeNull();
  expect(screen.getByText(secondEmail)).toBeTruthy();
  const cached = JSON.stringify(
    store.cache.getQueriesData({ queryKey: ["private"] }),
  );
  expect(cached).not.toContain(email);
  expect(cached).not.toContain(active.csrfToken);
  expect(post).not.toHaveBeenCalled();
});

test("bare account 403 stops until explicit retry", async () => {
  const { account, post } = open("/account", active);
  account.mockImplementationOnce(() => new Response(null, { status: 403 }));
  await screen.findByText(/Доступ запрещён/);
  expect(account).toHaveBeenCalledTimes(1);
  press("Повторить");
  await screen.findByText(email);
  expect(account).toHaveBeenCalledTimes(2);
  expect(post).not.toHaveBeenCalled();
});

test("failed read after logout hides private data and retries only a read after cooldown", async () => {
  const { post, read } = open("/account", active);
  await screen.findByText(email);
  vi.useFakeTimers();
  post.mockImplementationOnce(() => {
    read.mockImplementation(() => Response.json(guest));
    read.mockImplementationOnce(() => denied(503, "SERVICE_UNAVAILABLE", 2));
    return success();
  });
  await act(async () => {
    press("Выйти");
  });
  expect(screen.queryByText(email)).toBeNull();
  expect(screen.getByText(/Вы вышли из аккаунта/)).toBeTruthy();
  const previous = read.mock.calls.length;
  press(/Проверить сессию через/);
  expect(read).toHaveBeenCalledTimes(previous);
  await act(() => vi.advanceTimersByTimeAsync(2100));
  await act(async () => {
    press("Проверить сессию");
  });
  expect(read).toHaveBeenCalledTimes(previous + 1);
  expect(field("Пароль")).toBeTruthy();
  expect(post.mock.calls).toEqual([["/api/logout", null]]);
});

test("focus and bfcache restoration recheck before showing private data; close once on disposal", async () => {
  const { read, account, close, post } = open("/account", active);
  await screen.findByText(email);
  fireEvent(window, new Event("focus"));
  expect(screen.queryByText(email)).toBeNull();
  await screen.findByText(email);
  expect(account).toHaveBeenCalledTimes(2);
  fireEvent(window, new PageTransitionEvent("pagehide", { persisted: true }));
  expect(screen.queryByText(email)).toBeNull();
  expect(close).not.toHaveBeenCalled();
  read.mockImplementation(() => Response.json(guest));
  fireEvent(window, new PageTransitionEvent("pageshow", { persisted: true }));
  await screen.findByLabelText("Пароль");
  expect(screen.queryByText(email)).toBeNull();
  fireEvent(window, new PageTransitionEvent("pagehide", { persisted: false }));
  expect(close).toHaveBeenCalledTimes(1);
  expect(post).not.toHaveBeenCalled();
});

test("confirmed logout returns to the public home and clears all private queries", async () => {
  const { post, read, store } = open("/account", active);
  await screen.findByText(email);
  post.mockImplementationOnce(() => {
    read.mockImplementation(() => Response.json(guest));
    return success();
  });
  press("Выйти");
  await screen.findByRole("navigation", { name: "Аккаунт" });
  expect(post.mock.calls).toEqual([["/api/logout", null]]);
  expect(screen.queryByText(email)).toBeNull();
  expect(store.cache.getQueriesData({ queryKey: ["private"] })).toHaveLength(0);
});

test("a paused session read still permits a single explicit logout with the original proof", async () => {
  const { read, post, invalidate } = open("/account", active);
  await screen.findByText(email);
  read.mockImplementationOnce(() => denied(503, "SERVICE_UNAVAILABLE", 30));
  invalidate();
  await screen.findByText(/Сервис временно недоступен/);
  expect(screen.queryByText(email)).toBeNull();
  post.mockImplementationOnce(() => {
    read.mockImplementation(() => Response.json(guest));
    return success();
  });
  press("Выйти");
  await screen.findByLabelText("Пароль");
  expect(post.mock.calls).toEqual([["/api/logout", null]]);
});

test("a paused preflight before a reset permits logout without replaying the reset", async () => {
  const { read, post } = open("/forgot-password", active);
  await screen.findByLabelText("Электронная почта");
  fill("Электронная почта", email);
  read.mockImplementationOnce(() => denied(503, "SERVICE_UNAVAILABLE", 30));
  press("Получить код");
  await screen.findByRole("button", { name: /Проверить сессию через/ });
  expect(post).not.toHaveBeenCalled();
  read.mockImplementation(() => Response.json(guest));
  press("Выйти");
  await waitFor(() => expect(post.mock.calls).toEqual([["/api/logout", null]]));
});

test("a 503 on logout does not offer a second attempt during its cooldown", async () => {
  const { post } = open("/account", active);
  await screen.findByText(email);
  post.mockImplementationOnce(() => denied(503, "SERVICE_UNAVAILABLE", 30));
  press("Выйти");
  await screen.findByRole("button", { name: /Проверить сессию через/ });
  expect(screen.queryByRole("button", { name: "Выйти" })).toBeNull();
  expect(post.mock.calls).toEqual([["/api/logout", null]]);
});

test("focus during a session cooldown cannot leave the page in an indefinite checking state", async () => {
  const { read, invalidate, post } = open("/login");
  await screen.findByLabelText("Пароль");
  read.mockImplementationOnce(() => denied(503, "SERVICE_UNAVAILABLE", 30));
  invalidate();
  await screen.findByText(/Сервис временно недоступен/);
  const attempts = read.mock.calls.length;
  fireEvent(window, new PageTransitionEvent("pagehide", { persisted: true }));
  fireEvent(window, new PageTransitionEvent("pageshow", { persisted: true }));
  expect(read).toHaveBeenCalledTimes(attempts);
  expect(
    screen.getByRole("button", { name: /Проверить сессию через/ }),
  ).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

test("refused registration policy can be retried explicitly, with no background loop", async () => {
  const { config, post } = open("/signup");
  config.mockImplementationOnce(() => new Response(null, { status: 403 }));
  await screen.findByText(/Доступ запрещён/);
  expect(config).toHaveBeenCalledTimes(1);
  press("Повторить");
  await screen.findByLabelText("Электронная почта");
  expect(config).toHaveBeenCalledTimes(2);
  expect(post).not.toHaveBeenCalled();
});

test("invalid verification tokens focus the code and allow correction", async () => {
  const { post } = open(link("signup"));
  await screen.findByLabelText("Новый пароль");
  post.mockImplementationOnce(() => denied(400, "INVALID_VERIFICATION_TOKEN"));
  fill("Новый пароль", password);
  press("Завершить регистрацию");
  await screen.findByText(/Код неверный/);
  await waitFor(() =>
    expect(document.activeElement).toBe(field("Код из письма")),
  );
  fill("Код из письма", "001234");
  press("Завершить регистрацию");
  await screen.findByText(/Регистрация завершена/);
  expect(post).toHaveBeenCalledTimes(2);
});

test("unsupported browsers do not fall back to an uncoordinated request", async () => {
  vi.stubGlobal("BroadcastChannel", undefined);
  const request = vi.fn();
  vi.stubGlobal("fetch", request);
  browser = startBrowser();
  expect(browser.store.getState().status).toBe("unsupported");
  fireEvent(window, new PageTransitionEvent("pagehide", { persisted: true }));
  fireEvent(window, new PageTransitionEvent("pageshow", { persisted: true }));
  expect(browser.store.getState().status).toBe("unsupported");
  expect(request).not.toHaveBeenCalled();
});

test("a consumed link populates only the input property, never an HTML attribute", async () => {
  const { post } = open(link("signup"));
  await screen.findByLabelText("Код из письма");
  expect(field("Код из письма").value).toBe("012345");
  expect(field("Код из письма").hasAttribute("value")).toBe(false);
  expect(post).not.toHaveBeenCalled();
});

test("history navigation to a clean verification URL drops the old challenge", async () => {
  const { post } = open(link("signup"));
  await screen.findByLabelText("Код из письма");
  fill("Новый пароль", password);
  history.replaceState({ idx: 2 }, "", "/verify-email");
  fireEvent(window, new PopStateEvent("popstate"));
  await waitFor(() =>
    expect(screen.queryByLabelText("Новый пароль")).toBeNull(),
  );
  expect(post).not.toHaveBeenCalled();
});

test("a rejected recovery code stays in the selected mode and requires explicit correction", async () => {
  const { post } = open(link("reset"));
  await screen.findByLabelText("Новый пароль");
  fill("Новый пароль", password);
  press("Ввести второй фактор");
  press("Использовать резервный код");
  fill("Резервный код", "e".repeat(32));
  post.mockImplementationOnce(factorRequired);
  press("Сбросить пароль");
  await screen.findByText(/Код не подошёл/);
  expect(document.activeElement).toBe(field("Резервный код"));
  expect(post).toHaveBeenCalledTimes(1);
});

test("access to browser APIs may be blocked even if the constructor exists", () => {
  vi.stubGlobal("navigator", { locks: { request: vi.fn() } });
  vi.stubGlobal(
    "BroadcastChannel",
    class {
      constructor() {
        throw new DOMException("blocked", "SecurityError");
      }
    },
  );
  const request = vi.fn();
  vi.stubGlobal("fetch", request);
  browser = startBrowser();
  expect(browser.store.getState().status).toBe("unsupported");
  expect(request).not.toHaveBeenCalled();
});
