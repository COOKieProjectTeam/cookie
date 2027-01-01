import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { MemoryRouter, Routes, Route } from "react-router";
import { afterEach, expect, test, vi } from "vitest";
import { AccountPage } from "@/pages/account";
import { LoginPage } from "@/pages/auth";
import { createSessionStore, SessionContext } from "@/entities/session";
import { createBrowserSessionClient } from "@/shared/api";

const account = "/api/account";
const locale = account + "/locale";
const email = account + "/email/change/";
const factor = account + "/2fa/";
const deletion = account + "/deletion/";
const lookup = "/api/deletion/status";
const password = "synthetic password";
const address = "first@example.invalid";
const guest = { authenticated: false, csrfToken: "g".repeat(43) };
const expiresAt = new Date(Date.now() + 600000).toISOString();
const empty = () => new Response(null, { status: 204 });
const limited = () =>
  Response.json(
    { code: "RATE_LIMITED" },
    { status: 429, headers: { "Retry-After": "9" } },
  );
const button = (name: string | RegExp) => screen.findByRole("button", { name });
async function click(name: string | RegExp) {
  fireEvent.click(await button(name));
}
function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
}

// Exercise the generated client, store and router together against synthetic
// wire responses. Only the browser primitives and the BFF are substituted.
async function mount() {
  const state = {
    session: { authenticated: true, csrfToken: "a".repeat(43) },
    user: { id: "first", email: address, twoFactorEnabled: false },
  };
  vi.stubGlobal("navigator", {
    locks: { request: (_key: string, task: () => Promise<unknown>) => task() },
  });
  vi.stubGlobal(
    "BroadcastChannel",
    class {
      postMessage() {}
      close() {}
    },
  );
  const handlers = new Map<string, () => Response | Promise<Response>>([
    ["GET /api/session", () => Response.json(state.session)],
    ["GET " + account, () => Response.json(state.user)],
  ]);
  const writes: { url: string; body: unknown }[] = [];
  vi.stubGlobal("fetch", async (url: string, init: RequestInit) => {
    if (init.method !== "GET")
      writes.push({
        url,
        body: init.body ? JSON.parse(String(init.body)) : undefined,
      });
    const respond = handlers.get(init.method + " " + url);
    if (!respond) return new Response(null, { status: 404 });
    return respond();
  });
  const cache = new QueryClient();
  let broadcast!: () => void;
  const store = createSessionStore(cache, (invalidate) => {
    broadcast = () => invalidate?.();
    return createBrowserSessionClient(invalidate);
  });
  await store.check();
  render(
    <SessionContext.Provider value={store}>
      <QueryClientProvider client={cache}>
        <MemoryRouter initialEntries={["/account"]}>
          <Routes>
            <Route path="/account" element={<AccountPage />} />
            <Route path="/login" element={<LoginPage />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>
    </SessionContext.Provider>,
  );
  await screen.findByText(address);
  return { state, handlers, writes, store, broadcast };
}

afterEach(() => {
  vi.restoreAllMocks();
  cleanup();
  vi.unstubAllGlobals();
});

test.each(["INVALID_CREDENTIALS", "PASSWORD_TOO_LONG"])(
  "a server refusal %s focuses the password after account revalidation",
  async (code) => {
    const { handlers } = await mount();
    handlers.set("POST " + email + "start", () =>
      Response.json(
        { code },
        { status: code === "INVALID_CREDENTIALS" ? 401 : 400 },
      ),
    );
    handlers.set("GET " + email + "pending", () =>
      Response.json({ challenges: [] }),
    );
    await click("Почта");
    fill("Новая почта", "new@example.invalid");
    fill("Текущий пароль", password);
    await click("Запросить код");
    await screen.findByText(/Проверьте .*парол/);
    await button("Запросить код");
    expect(
      document.activeElement === screen.getByLabelText("Текущий пароль"),
    ).toBe(true);
  },
);

test.each(["close", "expire", "switch"])(
  "pending confirmation survives %s until the one-time result",
  async (reason) => {
    const { handlers, state, writes } = await mount();
    let finish!: (value: Response) => void;
    handlers.set("POST " + factor + "setup", () =>
      Response.json({ secret: "secret", provisioningUri: "unused", expiresAt }),
    );
    handlers.set(
      "POST " + factor + "confirm",
      () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    );
    await click("Двухфакторная аутентификация");
    fill("Текущий пароль", password);
    await click("Настроить 2FA");
    await screen.findByText("secret");
    fill("Текущий пароль", password);
    fill("Код из приложения", "123456");
    await click("Подключить 2FA");
    await waitFor(() => expect(writes).toHaveLength(2));
    if (reason === "expire") {
      vi.spyOn(Date, "now").mockReturnValue(Date.parse(expiresAt) + 1);
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 1100));
      });
    } else {
      const leave = await button(
        reason === "close" ? "Закрыть настройку" : "Язык",
      );
      act(() => leave.click());
    }
    state.user.twoFactorEnabled = true;
    finish(Response.json({ recoveryCodes: ["one-time-code"] }));
    await screen.findByText("one-time-code");
  },
);

test("a failed preflight after a broadcast never restores a superseded setup key", async () => {
  const { handlers, state, broadcast, writes } = await mount();
  handlers.set("POST " + factor + "setup", () =>
    Response.json({
      secret: "replaced-secret",
      provisioningUri: "unused",
      expiresAt,
    }),
  );
  await click("Двухфакторная аутентификация");
  fill("Текущий пароль", password);
  await click("Настроить 2FA");
  await screen.findByText("replaced-secret");
  fill("Текущий пароль", password);
  fill("Код из приложения", "123456");
  let finish!: (value: Response) => void;
  handlers.set(
    "GET /api/session",
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  await click("Подключить 2FA");
  await waitFor(() => expect(finish).toBeDefined());
  act(broadcast);
  handlers.set("GET /api/session", () => Response.json(state.session));
  finish(new Response(null, { status: 500 }));
  await screen.findByText(address);
  expect(screen.queryByText("replaced-secret")).toBeNull();
  await button("Настроить 2FA");
  expect(writes).toHaveLength(1);
});

test.each([true, false])(
  "pending enrollment distinguishes another write from its own invalidation (accepted: %s)",
  async (accepted) => {
    const { handlers, state, broadcast, writes } = await mount();
    let finish!: (value: Response) => void;
    handlers.set("POST " + factor + "setup", () =>
      Response.json({
        secret: "replaced-secret",
        provisioningUri: "unused",
        expiresAt,
      }),
    );
    handlers.set(
      "POST " + factor + "confirm",
      () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    );
    await click("Двухфакторная аутентификация");
    fill("Текущий пароль", password);
    await click("Настроить 2FA");
    await screen.findByText("replaced-secret");
    fill("Текущий пароль", password);
    fill("Код из приложения", "123456");
    await click("Подключить 2FA");
    await waitFor(() => expect(writes).toHaveLength(2));
    act(broadcast);
    state.user.twoFactorEnabled = accepted;
    finish(
      accepted
        ? Response.json({ recoveryCodes: ["fresh-code"] })
        : Response.json({ code: "SECOND_FACTOR_REQUIRED" }, { status: 401 }),
    );
    await screen.findByText(address);
    expect(screen.queryByText("replaced-secret")).toBeNull();
    if (accepted) await screen.findByText("fresh-code");
    else await button("Настроить 2FA");
  },
);

test("own invalidation and a focus check keep codes, a later cross-tab write discards them", async () => {
  const { handlers, state, broadcast, store } = await mount();
  state.user.twoFactorEnabled = true;
  act(() => store.invalidate());
  handlers.set("POST " + factor + "recovery-codes", () =>
    Response.json({ recoveryCodes: ["old-code"] }),
  );
  await click("Двухфакторная аутентификация");
  await click("Заменить резервные коды");
  fill("Текущий пароль", password);
  fill("Код из приложения", "123456");
  await click("Получить новые коды");
  await screen.findByText("old-code");
  act(() => store.invalidate());
  await screen.findByText("old-code");
  act(broadcast);
  await screen.findByText(address);
  expect(screen.queryByText("old-code")).toBeNull();
});

test.each([true, false])(
  "lost enrollment response preserves instructions when 2FA was enabled (concurrent write: %s)",
  async (concurrent) => {
    const { handlers, state, writes, broadcast } = await mount();
    handlers.set("POST " + factor + "setup", () =>
      Response.json({ secret: "secret", provisioningUri: "unused", expiresAt }),
    );
    handlers.set("POST " + factor + "confirm", () => {
      state.user.twoFactorEnabled = true;
      if (concurrent) broadcast();
      throw new Error("offline");
    });
    await click("Двухфакторная аутентификация");
    fill("Текущий пароль", password);
    await click("Настроить 2FA");
    await screen.findByText("secret");
    fill("Текущий пароль", password);
    fill("Код из приложения", "123456");
    await click("Подключить 2FA");
    await button("Заменить резервные коды");
    expect(screen.queryByText(/запросите новый набор/)).not.toBeNull();
    expect(writes).toHaveLength(2);
  },
);

test("focus retains edits only for an unchanged version and existing session target", async () => {
  const { handlers, store } = await mount();
  let version = 1;
  handlers.set("GET " + locale, () => Response.json({ version, locale: "ru" }));
  const sessions = ["here", "there"].map((id) => ({
    id,
    current: id === "here",
    createdAt: expiresAt,
    expiresAt,
    lastActivityAt: expiresAt,
  }));
  handlers.set("GET " + account + "/sessions", () =>
    Response.json({ sessions }),
  );
  await click("Язык");
  fireEvent.change(await screen.findByRole("combobox"), {
    target: { value: "en" },
  });
  act(() => store.invalidate());
  expect((await screen.findByRole<HTMLSelectElement>("combobox")).value).toBe(
    "en",
  );
  version++;
  act(() => store.invalidate());
  expect((await screen.findByRole<HTMLSelectElement>("combobox")).value).toBe(
    "ru",
  );
  await click("Устройства и сеансы");
  fireEvent.click(await screen.findByRole("radio", { name: /Другой сеанс/ }));
  act(() => store.invalidate());
  expect(
    (
      await screen.findByRole<HTMLInputElement>("radio", {
        name: /Другой сеанс/,
      })
    ).checked,
  ).toBe(true);
  sessions.pop();
  act(() => store.invalidate());
  await screen.findByRole("radio", { name: /Текущий сеанс/ });
  expect(screen.queryByRole("radio", { checked: true })).toBeNull();
});

test("factor step changes move focus to the form and back to the trigger", async () => {
  const { store, state } = await mount();
  state.user.twoFactorEnabled = true;
  act(() => store.invalidate());
  await click("Двухфакторная аутентификация");
  (await button("Отключить 2FA")).focus();
  await click("Отключить 2FA");
  expect(
    document.activeElement === screen.getByLabelText("Текущий пароль"),
  ).toBe(true);
  await click("Отмена");
  expect(document.activeElement === (await button("Отключить 2FA"))).toBe(true);
});

test("explicit default language save, stale version reread and explicit decision", async () => {
  const { handlers, writes } = await mount();
  let current = { version: 1, locale: "ru" };
  handlers.set("GET " + locale, () => Response.json(current));
  handlers.set("PATCH " + locale, () => {
    if (current.version === 1) {
      current = { version: 2, locale: "en" };
      return Response.json({ code: "VERSION_CONFLICT" }, { status: 409 });
    }
    return Response.json({ ...current, version: ++current.version });
  });
  await click("Язык");
  await click("Сохранить язык");
  await screen.findByText(/Язык уже изменился/);
  expect(document.activeElement).toBe(screen.getByRole("alert"));
  expect(screen.getByRole<HTMLSelectElement>("combobox").value).toBe("en");
  expect(writes).toEqual([{ url: locale, body: { version: 1, locale: "ru" } }]);
  await click("Сохранить язык");
  await screen.findByText("Язык сохранён.");
  expect(writes[1]?.body).toEqual({ version: 2, locale: "en" });
});

test("a new email challenge clears the previous code error", async () => {
  const { handlers } = await mount();
  const challenges = [{ challengeId: "old-ticket", expiresAt }];
  handlers.set("GET " + email + "pending", () => Response.json({ challenges }));
  handlers.set("POST " + email + "complete", () =>
    Response.json({ code: "INVALID_VERIFICATION_TOKEN" }, { status: 400 }),
  );
  handlers.set("POST " + email + "start", () => {
    const receipt = { challengeId: "fresh-ticket", expiresAt };
    challenges.push(receipt);
    return Response.json(receipt, { status: 202 });
  });
  await click("Почта");
  await button("Подтвердить новую почту");
  fill("Код из письма", "012345");
  await click("Подтвердить новую почту");
  await screen.findByText(/Код неверный/);
  fill("Новая почта", "fresh@example.invalid");
  fill("Текущий пароль", password);
  await click("Запросить код");
  await waitFor(() =>
    expect(screen.getByRole<HTMLSelectElement>("combobox").value).toBe(
      "fresh-ticket",
    ),
  );
  expect(
    screen.getByLabelText("Код из письма").getAttribute("aria-invalid"),
  ).toBe("false");
});

test("own invalidation and a throttled start preserve the selected email challenge", async () => {
  const { handlers, writes, state } = await mount();
  const first = { challengeId: "first-ticket", expiresAt };
  const challenges = [{ challengeId: "another-ticket", expiresAt }];
  handlers.set("GET " + email + "pending", () => Response.json({ challenges }));
  handlers.set("POST " + email + "start", () => {
    if (challenges.length > 1) return limited();
    challenges.push(first);
    return Response.json(first, { status: 202 });
  });
  handlers.set("POST " + email + "complete", () => {
    state.session = guest;
    return empty();
  });
  await click("Почта");
  for (let i = 0; i < 2; ++i) {
    await button("Запросить код");
    fill("Новая почта", "new@example.invalid");
    fill("Текущий пароль", password);
    await click("Запросить код");
    if (!i)
      await waitFor(() =>
        expect(screen.getByRole<HTMLSelectElement>("combobox").value).toBe(
          first.challengeId,
        ),
      );
  }
  expect((await button(/Запросить код через/)).hasAttribute("disabled")).toBe(
    true,
  );
  fill("Код из письма", "001234");
  await click("Подтвердить новую почту");
  await screen.findByText(/Почта изменена/);
  expect(writes).toHaveLength(3);
  expect(writes[2]?.body).toEqual({
    challengeId: first.challengeId,
    code: "001234",
  });
});

test("password changes require an explicit factor and submit only once", async () => {
  const { handlers, state, writes, store } = await mount();
  state.user.twoFactorEnabled = true;
  act(() => store.invalidate());
  handlers.set("POST " + account + "/password/change", () => {
    state.session = guest;
    return empty();
  });
  await click("Пароль");
  fill("Новый пароль", "next synthetic password");
  fill("Текущий пароль", password);
  fill("Код из приложения", "12");
  await click("Сменить пароль");
  expect(writes).toHaveLength(0);
  expect(document.activeElement).toBe(
    screen.getByLabelText("Код из приложения"),
  );
  fill("Код из приложения", "012345");
  const submit = await button("Сменить пароль");
  fireEvent.click(submit);
  fireEvent.click(submit);
  await screen.findByText(/Пароль изменён/);
  expect(writes).toEqual([
    {
      url: account + "/password/change",
      body: {
        currentPassword: password,
        newPassword: "next synthetic password",
        secondFactor: "012345",
      },
    },
  ]);
});

test("single and all revocation use disjoint targets", async () => {
  const { handlers, writes, state } = await mount();
  const sessions = ["here", "there"].map((id) => ({
    id,
    current: id === "here",
    createdAt: expiresAt,
    lastActivityAt: expiresAt,
    expiresAt,
  }));
  handlers.set("GET " + account + "/sessions", () =>
    Response.json({ sessions }),
  );
  handlers.set("POST " + account + "/sessions/revoke", () => {
    if (sessions.length === 1) state.session = guest;
    else sessions.pop();
    return empty();
  });
  await click("Устройства и сеансы");
  for (const name of [/Другой сеанс/, /Все сеансы/]) {
    fireEvent.click(await screen.findByRole("radio", { name }));
    fill("Текущий пароль", password);
    await click("Завершить выбранные сеансы");
    if (name.source === "Другой сеанс")
      await screen.findByText("Сеанс завершён.");
  }
  await screen.findByRole("heading", { name: "Вход" });
  expect(writes.map((item) => item.body)).toEqual([
    { currentPassword: password, sessionId: "there" },
    { currentPassword: password, all: true },
  ]);
});

test("enrollment and recovery codes are transient and never stored in the query cache", async () => {
  const { handlers, state, store, writes } = await mount();
  const secret = "synthetic-totp-secret";
  const issued = (prefix: string) =>
    Response.json({
      recoveryCodes: Array.from({ length: 10 }, (_, i) => prefix + i),
    });
  handlers.set("POST " + factor + "setup", () =>
    Response.json({ secret, provisioningUri: "unused", expiresAt }),
  );
  handlers.set("POST " + factor + "confirm", () => {
    state.user.twoFactorEnabled = true;
    return issued("first-code-");
  });
  handlers.set("POST " + factor + "recovery-codes", () =>
    issued("replacement-"),
  );
  handlers.set("POST " + factor + "disable", () => {
    state.user.twoFactorEnabled = false;
    return empty();
  });
  await click("Двухфакторная аутентификация");
  fill("Текущий пароль", password);
  await click("Настроить 2FA");
  await screen.findByText(secret);
  expect(JSON.stringify(store.cache.getQueriesData({}))).not.toContain(secret);
  fill("Текущий пароль", password);
  fill("Код из приложения", "123456");
  await click("Подключить 2FA");
  await screen.findByText("first-code-9");
  expect(screen.queryByText(secret)).toBeNull();
  expect(JSON.stringify(store.cache.getQueriesData({}))).not.toContain(
    "first-code",
  );
  await click("Закрыть коды");
  expect(screen.queryByText("first-code-9")).toBeNull();
  for (const [open, submit] of [
    ["Заменить резервные коды", "Получить новые коды"],
    ["Отключить 2FA", "Подтвердить отключение"],
  ] as const) {
    await click(open);
    fill("Текущий пароль", password);
    await click("Использовать резервный код");
    fill("Резервный код", "a".repeat(32));
    await click(submit);
    if (open.startsWith("Заменить")) {
      await screen.findByText("replacement-9");
      await click("Закрыть коды");
    }
  }
  await button("Настроить 2FA");
  expect(writes).toHaveLength(4);
});

test("a changed proof blocks a stale form before the write", async () => {
  const { state, writes } = await mount();
  await click("Пароль");
  fill("Новый пароль", "next synthetic password");
  fill("Текущий пароль", password);
  state.session = { authenticated: true, csrfToken: "b".repeat(43) };
  state.user = { ...state.user, id: "next", email: "next@example.invalid" };
  await click("Сменить пароль");
  await screen.findByText(state.user.email);
  expect(writes).toHaveLength(0);
  expect(screen.queryByDisplayValue(password)).toBeNull();
  expect(screen.queryByText(address)).toBeNull();
});

test("late enrollment response cannot be revealed to the next account", async () => {
  const { handlers, writes, state, store } = await mount();
  let finish!: (value: Response) => void;
  handlers.set(
    "POST " + factor + "setup",
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  await click("Двухфакторная аутентификация");
  fill("Текущий пароль", password);
  await click("Настроить 2FA");
  await waitFor(() => expect(writes).toHaveLength(1));
  state.session = { authenticated: true, csrfToken: "b".repeat(43) };
  state.user = { ...state.user, id: "next", email: "next@example.invalid" };
  act(() => store.invalidate());
  expect(screen.queryByText(address)).toBeNull();
  finish(
    Response.json({
      secret: "previous secret",
      provisioningUri: "unused",
      expiresAt,
    }),
  );
  await screen.findByText(state.user.email);
  await click("Двухфакторная аутентификация");
  expect(screen.queryByText("previous secret")).toBeNull();
  expect(screen.queryByDisplayValue(password)).toBeNull();
});

const ticket = {
  deletionRequestId: "ticket-one",
  status: "DELETION_PENDING",
  requestedAt: expiresAt,
};
test.each([true, false])(
  "a complete lookup replaces expired receipts, a failed lookup retains them (failed: %s)",
  async (failed) => {
    const { state, store, handlers } = await mount();
    state.session = guest;
    act(() => store.invalidate());
    handlers.set("POST " + lookup, () =>
      Response.json({ receipts: [ticket], uncertain: false }),
    );
    await click("Проверить статус удаления");
    await screen.findByText(/ticket-one/);
    if (failed) {
      handlers.set("POST " + lookup, () =>
        Response.json({ code: "SESSION_CHANGED" }, { status: 409 }),
      );
      await click("Проверить статус удаления");
      await screen.findByRole("alert");
      expect(screen.queryByText(/ticket-one/)).not.toBeNull();
    }
    handlers.set("POST " + lookup, () =>
      Response.json({ receipts: [], uncertain: false }),
    );
    await click("Проверить статус удаления");
    await screen.findByText(/Доступных квитанций нет/);
    expect(screen.queryByText(/ticket-one/)).toBeNull();
  },
);

test.each(["email", "password"])(
  "unknown %s change result survives the transition to guest",
  async (kind) => {
    const { handlers, state, writes } = await mount();
    const mail = kind === "email";
    handlers.set("GET " + email + "pending", () =>
      Response.json({ challenges: [{ challengeId: "ticket", expiresAt }] }),
    );
    handlers.set(
      "POST " + (mail ? email + "complete" : account + "/password/change"),
      () => {
        state.session = guest;
        throw new Error("offline");
      },
    );
    if (mail) {
      await click("Почта");
      await button("Подтвердить новую почту");
      fill("Код из письма", "123456");
      await click("Подтвердить новую почту");
    } else {
      await click("Пароль");
      fill("Новый пароль", "next synthetic password");
      fill("Текущий пароль", password);
      await click("Сменить пароль");
    }
    await screen.findByRole("heading", { name: "Вход" });
    expect(
      screen.queryByText(
        mail
          ? /Результат смены почты неизвестен/
          : /Результат смены пароля неизвестен/,
      ),
    ).not.toBeNull();
    expect(writes).toHaveLength(1);
  },
);

test("an unsuccessful change is not reported on an unrelated later logout", async () => {
  const { handlers, state, broadcast } = await mount();
  handlers.set("POST " + account + "/password/change", () => {
    throw new Error("offline");
  });
  await click("Пароль");
  fill("Новый пароль", "new synthetic password");
  fill("Текущий пароль", password);
  await click("Сменить пароль");
  await screen.findByText(/Результат смены пароля неизвестен/);
  await screen.findByText(address);
  state.session = guest;
  act(broadcast);
  await screen.findByRole("heading", { name: "Вход" });
  expect(screen.queryByText(/Результат смены пароля неизвестен/)).toBeNull();
});

test.each(["read", "prepare"])(
  "deletion stays available after a failed %s before the final request",
  async (phase) => {
    const { handlers, writes, state } = await mount();
    await click("Удаление аккаунта");
    fill("Текущий пароль", password);
    fireEvent.click(screen.getByRole("checkbox"));
    const unavailable = () =>
      Response.json(
        { code: "SERVICE_UNAVAILABLE" },
        { status: 503, headers: { "Retry-After": "1" } },
      );
    if (phase === "read") handlers.set("GET /api/session", unavailable);
    handlers.set("POST " + deletion + "prepare", unavailable);
    await click("Удалить аккаунт");
    if (phase === "read") {
      await button(/Проверить сессию через/);
      handlers.set("GET /api/session", () => Response.json(state.session));
      await waitFor(
        () =>
          expect(
            screen.getByRole<HTMLButtonElement>("button", {
              name: "Проверить сессию",
            }).disabled,
          ).toBe(false),
        { timeout: 3000 },
      );
      await click("Проверить сессию");
    }
    await screen.findByText(address);
    await waitFor(
      () =>
        expect(
          screen.getByRole<HTMLButtonElement>("button", {
            name: "Удалить аккаунт",
          }).disabled,
        ).toBe(false),
      { timeout: 3000 },
    );
    expect(writes.map((item) => item.url)).toEqual(
      phase === "read" ? [] : [deletion + "prepare"],
    );
  },
);

test("settings do not skip the password or clear unfinished factors during a focus check", async () => {
  const { handlers, state, store, writes } = await mount();
  state.user.twoFactorEnabled = true;
  const challenges = [{ challengeId: "pending-token", expiresAt }];
  handlers.set("GET " + email + "pending", () => Response.json({ challenges }));
  act(() => store.invalidate());
  await click("Почта");
  await screen.findByLabelText("Код из письма");
  const second = screen.getByLabelText<HTMLInputElement>("Код из приложения");
  expect(document.activeElement === second).toBe(false);
  fill("Код из приложения", "00012");
  fill("Код из письма", "0012");
  act(() => store.invalidate());
  await screen.findByText(address);
  await screen.findByRole("button", { name: "Подтвердить новую почту" });
  expect(screen.getByLabelText<HTMLInputElement>("Код из письма").value).toBe(
    "0012",
  );
  expect(
    screen.getByLabelText<HTMLInputElement>("Код из приложения").value,
  ).toBe("00012");
  await click("Использовать резервный код");
  expect(
    document.activeElement === screen.getByLabelText("Резервный код"),
  ).toBe(true);
  challenges[0] = { challengeId: "new-token", expiresAt };
  act(() => store.invalidate());
  await screen.findByRole("button", { name: "Подтвердить новую почту" });
  expect(screen.getByLabelText<HTMLInputElement>("Код из письма").value).toBe(
    "",
  );
  expect(writes).toHaveLength(0);
});

test("lost deletion with a still-active session cannot be resubmitted by toggling sections", async () => {
  const { handlers, writes } = await mount();
  handlers.set("POST " + deletion + "prepare", empty);
  handlers.set("POST " + deletion + "request", () => {
    throw new Error("offline");
  });
  await click("Удаление аккаунта");
  fill("Текущий пароль", password);
  fireEvent.click(screen.getByRole("checkbox"));
  await click("Удалить аккаунт");
  await screen.findByText(/Результат удаления неизвестен/);
  await click("Язык");
  await click("Удаление аккаунта");
  expect(screen.queryByRole("button", { name: "Удалить аккаунт" })).toBeNull();
  expect(writes).toHaveLength(2);
});
test.each([true, false])(
  "deletion requires consent, then manual lookup (lost response: %s)",
  async (lost) => {
    const { state, handlers, writes } = await mount();
    handlers.set("POST " + deletion + "prepare", empty);
    handlers.set("POST " + deletion + "request", () => {
      state.session = guest;
      if (lost) throw new Error("offline");
      return Response.json(
        { ...ticket, statusAvailable: true },
        { status: 202 },
      );
    });
    handlers.set("POST " + lookup, () =>
      Response.json({ receipts: [ticket], uncertain: false }),
    );
    await click("Удаление аккаунта");
    fill("Текущий пароль", password);
    await click("Удалить аккаунт");
    expect(writes).toHaveLength(0);
    fireEvent.click(screen.getByRole("checkbox"));
    await click("Удалить аккаунт");
    await screen.findByText(
      lost ? /Ответ на запрос удаления/ : /ticket-one принят/,
    );
    expect(writes.map((item) => item.url)).toEqual([
      deletion + "prepare",
      deletion + "request",
    ]);
    await click("Проверить статус удаления");
    await screen.findByText(/Удаление в обработке/);
    expect(writes).toHaveLength(3);
  },
);

test("unavailable status and a previous completed ticket do not confirm the new deletion", async () => {
  const { state, handlers } = await mount();
  handlers.set("POST " + deletion + "prepare", empty);
  handlers.set("POST " + deletion + "request", () => {
    state.session = guest;
    return Response.json(
      { ...ticket, statusAvailable: false },
      { status: 202 },
    );
  });
  handlers.set("POST " + lookup, () =>
    Response.json({
      receipts: [
        {
          ...ticket,
          deletionRequestId: "earlier",
          status: "DELETED",
          completedAt: expiresAt,
        },
      ],
      uncertain: true,
    }),
  );
  await click("Удаление аккаунта");
  fill("Текущий пароль", password);
  fireEvent.click(screen.getByRole("checkbox"));
  await click("Удалить аккаунт");
  await screen.findByText(/Статус этого запроса недоступен/);
  await click("Проверить статус удаления");
  await screen.findByText(/неполные данные/);
  expect(screen.getByText(/Аккаунт удалён/).textContent).toContain("earlier");
  expect(screen.getByText(/ticket-one/).textContent).not.toContain(
    "Аккаунт удалён",
  );
});

test("anonymous status retains independent receipts on partial results, delay and missing marker", async () => {
  const { state, store, handlers, writes } = await mount();
  state.session = guest;
  act(() => store.invalidate());
  handlers.set("POST " + lookup, () =>
    Response.json({ receipts: [ticket], uncertain: false }),
  );
  await click("Проверить статус удаления");
  await screen.findByText(/ticket-one/);
  handlers.set("POST " + lookup, () =>
    Response.json({ code: "MISSING_BROWSER_RECEIPT" }, { status: 403 }),
  );
  await click("Проверить статус удаления");
  await screen.findByText(/В этом браузере нет квитанции/);
  handlers.set("POST " + lookup, () =>
    Response.json(
      {
        receipts: [{ ...ticket, deletionRequestId: "ticket-two" }],
        uncertain: true,
      },
      { headers: { "Retry-After": "9" } },
    ),
  );
  await click("Проверить статус удаления");
  expect(
    (await button(/Проверить статус удаления через/)).hasAttribute("disabled"),
  ).toBe(true);
  expect(screen.getByText(/неполные данные/)).toBeTruthy();
  expect(screen.getByText(/ticket-one/)).toBeTruthy();
  expect(screen.getByText(/ticket-two/)).toBeTruthy();
  expect(screen.queryByText(/Аккаунт удалён/)).toBeNull();
  expect(writes).toHaveLength(3);
});
