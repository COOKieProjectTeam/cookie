import { QueryClient } from "@tanstack/react-query";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, expect, test, vi } from "vitest";
import {
  BrowserOperationError,
  SessionUnavailableError,
  SessionReadAfterLogoutError,
  type OwnerClient,
  type Snapshot,
} from "@/shared/api";
import { createOwnerSession } from "../model/session";
import { OwnerPage } from "./OwnerPage";

// Synthetic credentials only. The real form flow runs separately on the local HTTPS stack.
const guest = { authenticated: false, csrfToken: "guest" };
const active = { authenticated: true, csrfToken: "active" };
const key = "A".repeat(32);
const password = "synthetic value for tests";
const secret = "b".repeat(43);
const setup = () => ({
  totpUri:
    "otpauth://totp/Ritoma%20Admin:fixture?secret=" +
    key +
    "&issuer=Ritoma%20Admin&algorithm=SHA1&digits=6&period=30",
  expiresAt: new Date(Date.now() + 600000),
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

function fixture(path = "/activate", initial: Snapshot = guest) {
  let current = initial;
  let invalidate: () => void;
  const api = {
    read: vi.fn<OwnerClient["read"]>(async () => ({ ...current })),
    startActivation: vi.fn<OwnerClient["startActivation"]>(async () => {
      invalidate();
      return setup();
    }),
    confirmActivation: vi.fn<OwnerClient["confirmActivation"]>(async () => {
      invalidate();
    }),
    login: vi.fn<OwnerClient["login"]>(async () => {
      current = active;
      invalidate();
      return active;
    }),
    logout: vi.fn<OwnerClient["logout"]>(async () => {
      current = guest;
      invalidate();
      return guest;
    }),
    close: vi.fn(),
  };
  const cache = new QueryClient();
  const session = createOwnerSession(cache, (notify) => {
    invalidate = notify;
    return api;
  });
  render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route
          path="/activate"
          element={<OwnerPage session={session} activation />}
        />
        <Route path="/login" element={<OwnerPage session={session} />} />
      </Routes>
    </MemoryRouter>,
  );
  session.refresh();
  return {
    api,
    session,
    cache,
    notify: (next = current) => {
      current = next;
      invalidate();
    },
  };
}

function input(name: string) {
  return screen.getByLabelText<HTMLInputElement>(name);
}
function fill(name: string, value: string) {
  fireEvent.change(input(name), { target: { value } });
}
const send = (name: string) =>
  fireEvent.click(screen.getByRole("button", { name }));
async function begin() {
  await screen.findByRole("button", { name: "Получить ключ" });
  fill("Секрет активации", secret);
  fill("Новый пароль", password);
  fill("Повторите пароль", password);
  send("Получить ключ");
}
async function signIn(login = "first.owner") {
  await screen.findByRole("button", { name: "Войти" });
  fill("Логин владельца", login);
  fill("Пароль", password);
  fill("Код из приложения", "013456");
  send("Войти");
}

test.each(["first.owner", "second.owner"])(
  "one-time activation, independent login and logout for %s",
  async (login) => {
    const { api, cache } = fixture();
    await begin();
    expect((await screen.findByText(key)).tagName).toBe("CODE");
    expect(screen.queryByRole("img")).toBeNull();
    expect(api.startActivation).toHaveBeenCalledWith(guest, {
      secret,
      password,
    });
    expect(document.body.innerHTML).not.toContain("otpauth:");
    expect(cache.getQueryCache().getAll()).toHaveLength(0);
    expect(cache.getMutationCache().getAll()).toHaveLength(0);
    fill("Код из приложения", "012345");
    send("Подтвердить активацию");
    await screen.findByRole("heading", { name: "Доступ активирован" });
    expect(api.confirmActivation).toHaveBeenCalledWith(guest, {
      code: "012345",
    });
    expect(screen.queryByText(key)).toBeNull();
    expect(api.login).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("link", { name: "Перейти ко входу" }));
    await signIn(login);
    await screen.findByRole("button", { name: "Выйти" });
    expect(api.login).toHaveBeenCalledWith(guest, {
      login,
      password,
      secondFactor: "013456",
    });
    send("Выйти");
    await screen.findByRole("button", { name: "Войти" });
    expect(api.logout).toHaveBeenCalledExactlyOnceWith(active);
  },
);

test("wrong password confirmation is local and no start is sent", async () => {
  const { api } = fixture();
  await screen.findByRole("button", { name: "Получить ключ" });
  fill("Секрет активации", secret);
  fill("Новый пароль", password);
  fill("Повторите пароль", password + "!");
  send("Получить ключ");
  expect(screen.getByRole("alert").textContent).toContain("не совпадают");
  expect(document.activeElement).toBe(input("Повторите пароль"));
  expect(input("Повторите пароль").getAttribute("aria-invalid")).toBe("true");
  expect(api.startActivation).not.toHaveBeenCalled();
});

test("returning from an authenticator restores input focus only with the same proof", async () => {
  const { session, notify } = fixture("/login");
  await screen.findByRole("button", { name: "Войти" });
  const field = input("Код из приложения");
  field.focus();
  act(() => session.hide());
  // Browsers blur the hidden input during a session check.
  field.blur();
  await act(async () => session.refresh());
  expect(document.activeElement).toBe(field);
  await act(async () => notify({ ...guest, csrfToken: "other" }));
  expect(document.activeElement).not.toBe(input("Код из приложения"));
});

test("an unavailable preflight does not discard an unsubmitted confirmation", async () => {
  const { api, session } = fixture();
  await begin();
  await screen.findByText(key);
  api.confirmActivation.mockRejectedValueOnce(new SessionUnavailableError(2));
  api.read.mockRejectedValueOnce(new SessionUnavailableError(2));
  vi.useFakeTimers();
  await act(async () => {
    fill("Код из приложения", "123456");
    send("Подтвердить активацию");
  });
  act(() => vi.advanceTimersByTime(2100));
  await act(async () => session.refresh());
  expect(screen.getByText(key)).toBeTruthy();
  expect(screen.getByRole("alert").textContent).toContain("не отправлен");
  expect(api.confirmActivation).toHaveBeenCalledTimes(1);
  expect(api.login).not.toHaveBeenCalled();
});

test("one synchronous submit, own invalidation, denied code and explicit retry", async () => {
  const { api, notify } = fixture();
  let resolve!: (value: ReturnType<typeof setup>) => void;
  api.startActivation.mockImplementationOnce(
    () =>
      new Promise((done) => {
        resolve = done;
      }),
  );
  await screen.findByRole("button", { name: "Получить ключ" });
  const form = input("Секрет активации").form!;
  await begin();
  fireEvent.submit(form);
  expect(api.startActivation).toHaveBeenCalledTimes(1);
  expect(input("Секрет активации").value).toBe("");
  await act(async () => {
    notify();
    resolve(setup());
  });
  api.confirmActivation.mockImplementationOnce(async () => {
    notify();
    throw { response: new Response(null, { status: 401 }) };
  });
  fill("Код из приложения", "012345");
  send("Подтвердить активацию");
  expect((await screen.findByRole("alert")).textContent).toContain(
    "Код не принят",
  );
  expect(input("Код из приложения").value).toBe("");
  expect(screen.getByText(key)).toBeTruthy();
  expect(api.confirmActivation).toHaveBeenCalledTimes(1);
  fill("Код из приложения", "123456");
  send("Подтвердить активацию");
  await screen.findByRole("heading", { name: "Доступ активирован" });
  expect(api.confirmActivation).toHaveBeenCalledTimes(2);
});

test("expired enrollment removes the key without submitting", async () => {
  const { api } = fixture();
  await screen.findByRole("button", { name: "Получить ключ" });
  vi.useFakeTimers();
  await act(async () => {
    fill("Секрет активации", secret);
    fill("Новый пароль", password);
    fill("Повторите пароль", password);
    send("Получить ключ");
  });
  expect(screen.getByText(key)).toBeTruthy();
  act(() => vi.advanceTimersByTime(600001));
  expect(screen.queryByText(key)).toBeNull();
  expect(screen.getByRole("alert").textContent).toContain("истёк");
  expect(api.confirmActivation).not.toHaveBeenCalled();
});

test("lost confirmation never logs in or retries, clears enrollment and offers separate login", async () => {
  const { api, notify } = fixture();
  await begin();
  await screen.findByText(key);
  api.confirmActivation.mockImplementationOnce(async () => {
    notify();
    throw new Error("private diagnostic");
  });
  fill("Код из приложения", "012345");
  send("Подтвердить активацию");
  expect((await screen.findByRole("alert")).textContent).toContain(
    "неизвестен",
  );
  expect(document.body.innerHTML).not.toContain("private diagnostic");
  expect(screen.queryByText(key)).toBeNull();
  expect(api.login).not.toHaveBeenCalled();
  expect(api.confirmActivation).toHaveBeenCalledTimes(1);
});

test("proof changes, external signals and stale reads never restore old credentials or access", async () => {
  const { api, notify, session, cache } = fixture();
  await begin();
  await screen.findByText(key);
  cache.setQueryData(["private"], "fixture");
  act(() => notify());
  expect(screen.queryByText(key)).toBeNull();
  expect(cache.getQueryData(["private"])).toBeUndefined();
  await screen.findByRole("button", { name: "Получить ключ" });
  const original = session.getState().snapshot!;
  fill("Секрет активации", secret);
  let resolve!: (value: Snapshot) => void;
  api.read.mockImplementationOnce(
    () =>
      new Promise((done) => {
        resolve = done;
      }),
  );
  act(() => session.refresh());
  await act(async () => notify({ ...guest, csrfToken: "different" }));
  await act(async () => resolve(active));
  expect(screen.queryByRole("button", { name: "Выйти" })).toBeNull();
  expect(input("Секрет активации").value).toBe("");
  const sendStale = vi.fn();
  await session.submit(original, sendStale, vi.fn(), vi.fn());
  expect(sendStale).not.toHaveBeenCalled();
  act(() => session.close());
  expect(api.close).toHaveBeenCalledOnce();
});

test("a refusal in a neighboring tab before our own invalidation keeps a successful setup on the same nonce", async () => {
  const { api, notify } = fixture();
  api.startActivation.mockImplementationOnce(async () => {
    notify();
    await Promise.resolve();
    notify();
    return setup();
  });
  await begin();
  await screen.findByText(key);
  expect(api.startActivation).toHaveBeenCalledTimes(1);
});

test("a second signal changing the proof during a write discards its late setup", async () => {
  const { api, notify } = fixture();
  api.startActivation.mockImplementationOnce(async () => {
    notify();
    notify({ ...guest, csrfToken: "other" });
    return setup();
  });
  await begin();
  await screen.findByRole("button", { name: "Получить ключ" });
  expect(screen.queryByText(key)).toBeNull();
  expect(api.startActivation).toHaveBeenCalledTimes(1);
});

test("a denied login drops the old fields and never replays credentials", async () => {
  const { api, notify } = fixture("/login");
  api.login.mockImplementationOnce(async () => {
    notify();
    throw { response: new Response(null, { status: 401 }) };
  });
  await signIn();
  expect((await screen.findByRole("alert")).textContent).toContain(
    "Не удалось войти",
  );
  expect(input("Пароль").value).toBe("");
  expect(input("Код из приложения").value).toBe("");
  expect(api.login).toHaveBeenCalledTimes(1);
});

test.each([403, 409])(
  "bare refusal %i removes enrollment and does not repeat confirmation",
  async (status) => {
    const { api, notify } = fixture();
    await begin();
    await screen.findByText(key);
    api.confirmActivation.mockImplementationOnce(async () => {
      notify();
      throw { response: new Response(null, { status }) };
    });
    fill("Код из приложения", "123456");
    send("Подтвердить активацию");
    await screen.findByRole("alert");
    expect(screen.queryByText(key)).toBeNull();
    expect(api.confirmActivation).toHaveBeenCalledTimes(1);
    expect(api.read).toHaveBeenCalledTimes(3);
  },
);

test("refused logout is visible even if the session is still active", async () => {
  const { api, notify } = fixture("/login", active);
  await screen.findByRole("button", { name: "Выйти" });
  api.logout.mockImplementationOnce(async () => {
    notify(active);
    throw { response: new Response(null, { status: 403 }) };
  });
  send("Выйти");
  await screen.findByRole("button", { name: "Выйти" });
  expect(screen.getByRole("alert").textContent).toContain(
    "Выход не подтверждён",
  );
  expect(api.logout).toHaveBeenCalledTimes(1);
});

test("acknowledged logout followed by a failed session read offers only a read", async () => {
  const { api, notify } = fixture("/login", active);
  await screen.findByRole("button", { name: "Выйти" });
  api.logout.mockImplementationOnce(async () => {
    notify(guest);
    throw new SessionReadAfterLogoutError();
  });
  send("Выйти");
  await screen.findByRole("heading", { name: "Вы вышли" });
  send("Проверить сессию");
  await screen.findByRole("button", { name: "Войти" });
  expect(api.logout).toHaveBeenCalledTimes(1);
});

test("resuming with an existing key sends only confirmation", async () => {
  const { api } = fixture();
  await screen.findByRole("button", { name: "Ключ уже добавлен" });
  send("Ключ уже добавлен");
  fill("Код из приложения", "001122");
  send("Подтвердить активацию");
  await screen.findByRole("heading", { name: "Доступ активирован" });
  expect(api.startActivation).not.toHaveBeenCalled();
  expect(api.confirmActivation).toHaveBeenCalledExactlyOnceWith(guest, {
    code: "001122",
  });
});

test("invalid setup is never displayed as a URI, link or key", async () => {
  const { api } = fixture();
  api.startActivation.mockResolvedValueOnce({
    ...setup(),
    totpUri: "https://example.invalid/?secret=" + key,
  });
  await begin();
  await screen.findByRole("alert");
  expect(document.body.innerHTML).not.toContain(key);
  expect(document.body.innerHTML).not.toContain("example.invalid");
  expect(api.confirmActivation).not.toHaveBeenCalled();
});

test("a rate-limited action waits for Retry-After and a new submit", async () => {
  const { api, notify } = fixture("/login");
  await screen.findByRole("button", { name: "Войти" });
  api.login.mockImplementationOnce(async () => {
    notify();
    throw new BrowserOperationError(429, "RATE_LIMITED", 3);
  });
  vi.useFakeTimers();
  await act(async () => {
    fill("Логин владельца", "first.owner");
    fill("Пароль", password);
    fill("Код из приложения", "123456");
    send("Войти");
  });
  expect(screen.getByRole<HTMLButtonElement>("button").disabled).toBe(true);
  act(() => vi.advanceTimersByTime(3100));
  expect(screen.getByRole<HTMLButtonElement>("button").disabled).toBe(false);
  expect(screen.getByRole("alert").textContent).toBe("Слишком много попыток.");
  expect(api.login).toHaveBeenCalledTimes(1);
});

test("a forbidden read discards a pending key even if the previous nonce comes back", async () => {
  const { api, session } = fixture();
  await begin();
  await screen.findByText(key);
  api.read.mockRejectedValueOnce({
    response: new Response(null, { status: 403 }),
  });
  await act(async () => session.refresh());
  expect(screen.getByRole("alert").textContent).toContain("запрещён");
  await act(async () => {
    send("Проверить сессию");
  });
  expect(screen.queryByText(key)).toBeNull();
  expect(api.confirmActivation).not.toHaveBeenCalled();
});

test("a forbidden session check removes unsent passwords from the DOM", async () => {
  const { api, session } = fixture("/login");
  await screen.findByRole("button", { name: "Войти" });
  fill("Пароль", password);
  api.read.mockRejectedValueOnce({
    response: new Response(null, { status: 403 }),
  });
  await act(async () => session.refresh());
  expect(document.querySelector("input[type=password]")).toBeNull();
  await act(async () => {
    send("Проверить сессию");
  });
  expect(input("Пароль").value).toBe("");
});

test("a paused read still allows explicit logout with the last active proof", async () => {
  const { api, session } = fixture("/login", active);
  await screen.findByRole("button", { name: "Выйти" });
  api.read.mockRejectedValueOnce(new SessionUnavailableError(120));
  await act(async () => session.refresh());
  expect(screen.queryByText("Вы вошли как владелец")).toBeNull();
  send("Выйти");
  await screen.findByRole("button", { name: "Войти" });
  expect(api.logout).toHaveBeenCalledExactlyOnceWith(active);
});

test.each([true, false])(
  "leaving during a paused logout clears the previous cooldown (discard %s)",
  async (discard) => {
    const { api, session, notify } = fixture("/login", active);
    await screen.findByRole("button", { name: "Выйти" });
    api.read.mockRejectedValueOnce(new SessionUnavailableError(120));
    await act(async () => session.refresh());
    api.logout.mockImplementationOnce(async () => {
      session.hide(discard);
      notify(guest);
      return guest;
    });
    await act(async () => {
      send("Выйти");
    });
    expect(session.getState().snapshot?.authenticated).not.toBe(true);
    await act(async () => session.refresh());
    expect(screen.getByRole("button", { name: "Войти" })).toBeTruthy();
    expect(api.logout).toHaveBeenCalledExactlyOnceWith(active);
    expect(api.read).toHaveBeenCalledTimes(3);
  },
);

test("unavailable session hides active access and respects the read cooldown", async () => {
  const { api, session } = fixture("/login", active);
  await screen.findByRole("button", { name: "Выйти" });
  vi.useFakeTimers();
  api.read.mockRejectedValueOnce(new SessionUnavailableError(2));
  await act(async () => session.refresh());
  expect(screen.queryByText("Вы вошли как владелец")).toBeNull();
  expect(
    screen.getByRole<HTMLButtonElement>("button", { name: /Проверить сессию/ })
      .disabled,
  ).toBe(true);
  act(() => session.refresh());
  expect(api.read).toHaveBeenCalledTimes(2);
  act(() => vi.advanceTimersByTime(2100));
  await act(async () => {
    send("Проверить сессию");
  });
  expect(screen.getByRole("button", { name: "Выйти" })).toBeTruthy();
  expect(api.logout).not.toHaveBeenCalled();
});

test("hide and restore re-check access without an automatic login", async () => {
  const { api, session, notify } = fixture("/login", active);
  await screen.findByRole("button", { name: "Выйти" });
  act(() => session.hide(true));
  act(() => notify(guest));
  expect(screen.queryByText("Вы вошли как владелец")).toBeNull();
  act(() => session.refresh());
  await screen.findByRole("button", { name: "Войти" });
  expect(api.login).not.toHaveBeenCalled();
});
