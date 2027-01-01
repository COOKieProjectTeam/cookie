import { afterEach, expect, test, vi } from "vitest";
import {
  createBrowserSessionClient,
  SessionChangedError,
  SessionReadAfterLogoutError,
  SessionUnavailableError,
} from "./session";
import {
  BrowserApi,
  Configuration,
  type BrowserSession,
} from "../../../build/generated/openapi/browser";

const anonymous: BrowserSession = {
  authenticated: false,
  csrfToken: "a".repeat(43),
};
const active: BrowserSession = {
  authenticated: true,
  csrfToken: "b".repeat(43),
};
const browserLogin = { email: "demo@example.invalid", password: "synthetic" };

test("the browser transport keeps session requests on the page origin", async () => {
  const fetchApi = vi
    .fn<typeof fetch>()
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(
      new Response(null, { status: 503, headers: { "Retry-After": "9" } }),
    );
  // typescript-fetch defaults to http://localhost for a relative OpenAPI server.
  const api = new BrowserApi(
    new Configuration({ basePath: "", credentials: "same-origin", fetchApi }),
  );
  const bootstrap = await api.getBrowserSession();
  expect(bootstrap).toEqual(anonymous);
  const login = await api.loginBrowser({
    xCSRFToken: bootstrap.csrfToken,
    browserLogin,
  });
  expect(login).toEqual(active);
  await api.logoutBrowser({ xCSRFToken: login.csrfToken });
  expect(fetchApi.mock.calls).toEqual([
    [
      "/api/session",
      expect.objectContaining({
        method: "GET",
        headers: {},
        credentials: "same-origin",
      }),
    ],
    [
      "/api/login",
      expect.objectContaining({
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-Token": anonymous.csrfToken,
        },
        body: JSON.stringify(browserLogin),
      }),
    ],
    [
      "/api/logout",
      expect.objectContaining({
        method: "POST",
        credentials: "same-origin",
        headers: { "X-CSRF-Token": active.csrfToken },
      }),
    ],
  ]);
  await expect(api.getBrowserSession()).rejects.toMatchObject({
    response: { status: 503 },
  });
  expect(fetchApi).toHaveBeenCalledTimes(4);
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

function tabs() {
  const fetchApi = vi.fn<typeof fetch>();
  const postMessage = vi.fn();
  const locks = new Map<string, Promise<unknown>>();
  vi.stubGlobal("navigator", {
    locks: {
      request(name: string, action: () => Promise<unknown>) {
        const run = (locks.get(name) ?? Promise.resolve()).then(action);
        locks.set(
          name,
          run.catch(() => undefined),
        );
        return run;
      },
    },
  });
  vi.stubGlobal("fetch", fetchApi);
  const channels = new Set<TestChannel>();
  class TestChannel {
    onmessage: (() => void) | null = null;
    constructor(readonly name: string) {
      channels.add(this);
    }
    postMessage(data: unknown) {
      postMessage(data);
      for (const other of channels) {
        if (other !== this && other.name === this.name) other.onmessage?.();
      }
    }
    close() {
      channels.delete(this);
    }
  }
  vi.stubGlobal("BroadcastChannel", TestChannel);
  const invalidate = vi.fn();
  const invalidateNeighbor = vi.fn();
  return {
    first: createBrowserSessionClient(invalidate),
    second: createBrowserSessionClient(invalidateNeighbor),
    fetchApi,
    postMessage,
    invalidate,
    invalidateNeighbor,
  };
}

test("logout remains available if sign-in was disabled with the exact same proof", async () => {
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json({ ...active, authenticated: false }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(Response.json(anonymous));
  await expect(first.logout(active)).resolves.toEqual(anonymous);
  expect(fetchApi.mock.calls[1][0]).toBe("/api/logout");
});

test("a delayed login serializes the next tab and consumes the previous snapshot", async () => {
  const { first, second, fetchApi, postMessage, invalidate } = tabs();
  let release!: (response: Response) => void;
  const held = new Promise<Response>((resolve) => {
    release = resolve;
  });
  let acknowledge!: (response: Response) => void;
  const confirmation = new Promise<Response>((resolve) => {
    acknowledge = resolve;
  });
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockReturnValueOnce(held)
    .mockReturnValueOnce(confirmation)
    .mockResolvedValueOnce(Response.json(active));
  const login = first.login(anonymous, browserLogin);
  const other = second.login(anonymous, browserLogin);
  await vi.waitFor(() => expect(fetchApi).toHaveBeenCalledTimes(2));
  expect(fetchApi).toHaveBeenLastCalledWith(
    "/api/login",
    expect.objectContaining({
      method: "POST",
      credentials: "same-origin",
      mode: "same-origin",
      redirect: "error",
      headers: expect.objectContaining({ "X-CSRF-Token": anonymous.csrfToken }),
    }),
  );
  release(Response.json(active));
  await vi.waitFor(() => expect(fetchApi).toHaveBeenCalledTimes(3));
  expect(postMessage).not.toHaveBeenCalled();
  acknowledge(Response.json(active));
  await expect(login).resolves.toEqual(active);
  await expect(other).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/login",
    "/api/session",
    "/api/session",
  ]);
  expect(invalidate).toHaveBeenCalledOnce();
  expect(postMessage.mock.calls).toEqual([["invalidate"]]);
});

test.each([
  ["anonymous", anonymous],
  ["missing proof", { authenticated: true }],
  ["another authenticated session", { ...active, csrfToken: "c".repeat(43) }],
] as const)("login rejects an acknowledgement from %s", async (_, latest) => {
  const { first, fetchApi, invalidate, invalidateNeighbor } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(latest));
  await expect(first.login(anonymous, browserLogin)).rejects.toBeInstanceOf(
    SessionChangedError,
  );
  expect(invalidate).toHaveBeenCalledOnce();
  expect(invalidateNeighbor).toHaveBeenCalledOnce();
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/login",
    "/api/session",
  ]);
});

test("a failed acknowledgement honors Retry-After without resubmitting credentials", async () => {
  const { first, fetchApi, invalidateNeighbor } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(
      new Response(null, { status: 503, headers: { "Retry-After": "9" } }),
    );
  await expect(first.login(anonymous, browserLogin)).rejects.toMatchObject({
    status: 503,
    retryAfterSeconds: 9,
  });
  await expect(first.read()).rejects.toBeInstanceOf(SessionUnavailableError);
  expect(invalidateNeighbor).toHaveBeenCalledOnce();
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/login",
    "/api/session",
  ]);
});

test("an older tab cannot log out the replacement session even if both are authenticated", async () => {
  const { second, fetchApi } = tabs();
  fetchApi.mockResolvedValueOnce(
    Response.json({ ...active, csrfToken: "c".repeat(43) }),
  );
  await expect(second.logout(active)).rejects.toBeInstanceOf(
    SessionChangedError,
  );
  expect(fetchApi).toHaveBeenCalledTimes(1);
});

test("logout obtains a fresh anonymous proof before releasing the lock", async () => {
  const { first, second, fetchApi } = tabs();
  const updated = { ...anonymous, csrfToken: "d".repeat(43) };
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(Response.json(updated))
    .mockResolvedValueOnce(Response.json(updated));
  const logout = first.logout(active);
  const login = second.login(anonymous, browserLogin);
  await expect(logout).resolves.toEqual(updated);
  await expect(login).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/logout",
    "/api/session",
    "/api/session",
  ]);
});

test("a lost mutation response triggers a read before the next tab acts, never another POST", async () => {
  const { first, second, fetchApi, postMessage } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockRejectedValueOnce(new TypeError("disconnected"))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active));
  const login = first.login(anonymous, browserLogin);
  const current = second.read();
  await expect(login).rejects.toMatchObject({ name: "FetchError" });
  await expect(current).resolves.toEqual(active);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/login",
    "/api/session",
    "/api/session",
  ]);
  expect(postMessage.mock.calls).toEqual([["invalidate"]]);
});

test("a CSRF rejection never repeats a mutation", async () => {
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(new Response(null, { status: 403 }));
  await expect(first.logout(active)).rejects.toMatchObject({
    response: { status: 403 },
  });
  expect(fetchApi).toHaveBeenCalledTimes(2);
});

test("a tab closing while queued never submits its credentials", async () => {
  const { first, second, fetchApi } = tabs();
  fetchApi.mockResolvedValueOnce(Response.json(anonymous));
  const bootstrap = first.read();
  const queued = second.login(anonymous, browserLogin);
  second.close();
  await expect(bootstrap).resolves.toEqual(anonymous);
  await expect(queued).rejects.toThrow("closed");
  expect(fetchApi).toHaveBeenCalledTimes(1);
});

test("a neighboring tab receives invalidation without a session or proof", async () => {
  const { first, second, fetchApi, invalidateNeighbor, postMessage } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(Response.json(anonymous));
  await first.login(anonymous, browserLogin);
  expect(invalidateNeighbor).toHaveBeenCalledOnce();
  second.close();
  await first.logout(active);
  expect(invalidateNeighbor).toHaveBeenCalledOnce();
  expect(postMessage.mock.calls).toEqual([["invalidate"], ["invalidate"]]);
});

test("503 preserves the minimum delay before another lookup, including after a POST", async () => {
  vi.useFakeTimers();
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(
      new Response(null, { status: 503, headers: { "Retry-After": "9" } }),
    )
    .mockResolvedValueOnce(Response.json(active));
  await expect(first.login(anonymous, browserLogin)).rejects.toMatchObject({
    status: 503,
    retryAfterSeconds: 9,
  });
  vi.advanceTimersByTime(8999);
  await expect(first.read()).rejects.toBeInstanceOf(SessionUnavailableError);
  expect(fetchApi).toHaveBeenCalledTimes(2);
  vi.advanceTimersByTime(1);
  await expect(first.read()).resolves.toEqual(active);
});

test("closed tabs and unsupported browsers cannot issue unsynchronized requests", async () => {
  const { first, second, fetchApi } = tabs();
  first.close();
  await expect(first.login(anonymous, browserLogin)).rejects.toThrow("closed");
  vi.stubGlobal("navigator", {});
  await expect(second.logout(active)).rejects.toThrow("Web Locks");
  expect(fetchApi).not.toHaveBeenCalled();
});

test("cancelling an unacknowledged anonymous login preserves its nonce until logout", async () => {
  const { first, fetchApi } = tabs();
  const newer = { ...anonymous, csrfToken: "e".repeat(43) };
  fetchApi
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(Response.json(newer));
  await expect(first.logout(anonymous)).resolves.toEqual(newer);
  expect(fetchApi).toHaveBeenNthCalledWith(
    1,
    "/api/logout",
    expect.objectContaining({
      headers: { "X-CSRF-Token": anonymous.csrfToken },
    }),
  );
});

test.each([true, false])(
  "logout can end a paused session with its original proof (already paused %s)",
  async (paused) => {
    const { first, fetchApi } = tabs();
    fetchApi
      .mockResolvedValueOnce(
        new Response(null, { status: 503, headers: { "Retry-After": "9" } }),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(Response.json(anonymous));
    if (paused)
      await expect(first.read()).rejects.toBeInstanceOf(
        SessionUnavailableError,
      );
    await expect(first.logout(active)).resolves.toEqual(anonymous);
    expect(fetchApi).toHaveBeenNthCalledWith(
      2,
      "/api/logout",
      expect.objectContaining({
        headers: { "X-CSRF-Token": active.csrfToken },
      }),
    );
    expect(fetchApi).toHaveBeenCalledTimes(3);
  },
);

test("an acknowledged logout remains distinct from a failed follow-up read", async () => {
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(
      new Response(null, { status: 503, headers: { "Retry-After": "5" } }),
    );
  await expect(first.logout(active)).rejects.toBeInstanceOf(
    SessionReadAfterLogoutError,
  );
  await expect(first.read()).rejects.toBeInstanceOf(SessionUnavailableError);
  expect(fetchApi).toHaveBeenCalledTimes(3);
});

const challenge = {
  challengeId: "12345678-9123-4567-8111-111111111111",
  expiresAt: "2030-01-02T03:04:05Z",
};
const receipt = {
  deletionRequestId: "0199f6b6-661f-72e9-ad55-c42f68d233fa",
  status: "DELETION_PENDING",
  requestedAt: "2030-01-02T03:04:05Z",
};
const currentPassword = "a disposable password";
const empty = () => new Response(null, { status: 204 });
const failure = (status: number, code: string) =>
  Response.json({ code }, { status, headers: { "Retry-After": "5" } });

test("two tabs preserve an accepted change challenge despite a later bad password", async () => {
  const { first, second, fetchApi, postMessage } = tabs();
  let resolve!: (response: Response) => void;
  const promise = new Promise<Response>((ready) => {
    resolve = ready;
  });
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockReturnValueOnce(promise)
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(failure(401, "INVALID_CREDENTIALS"))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json({ challenges: [challenge] }))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty());
  const correct = first.startEmailChange(active, {
    email: "new@example.invalid",
    currentPassword,
  });
  const wrong = second.startEmailChange(active, {
    email: "other@example.invalid",
    currentPassword: "wrong",
  });
  await vi.waitFor(() => expect(fetchApi).toHaveBeenCalledTimes(2));
  resolve(Response.json(challenge, { status: 202 }));
  await expect(correct).resolves.toMatchObject({
    challengeId: challenge.challengeId,
  });
  await expect(wrong).rejects.toMatchObject({
    status: 401,
    code: "INVALID_CREDENTIALS",
  });
  const pending = await second.pendingEmailChanges(active);
  expect(pending.challenges.map((item) => item.challengeId)).toEqual([
    challenge.challengeId,
  ]);
  await second.completeEmailChange(active, {
    challengeId: challenge.challengeId,
    code: "001234",
  });
  expect(fetchApi.mock.calls.at(-1)?.[1]?.body).toBe(
    JSON.stringify({ challengeId: challenge.challengeId, code: "001234" }),
  );
  expect(postMessage.mock.calls).toEqual([
    ["invalidate"],
    ["invalidate"],
    ["invalidate"],
  ]);
});

test("explicitly saving the default language sends a versioned PATCH and never replays a 409", async () => {
  const { first, fetchApi } = tabs();
  const locale = { version: 1, locale: "ru" };
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(locale))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json({ ...locale, version: 2 }))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(failure(409, "VERSION_CONFLICT"));
  const value = await first.locale(active);
  await expect(first.updateLocale(active, value)).resolves.toEqual({
    ...locale,
    version: 2,
  });
  expect(fetchApi.mock.calls[3]).toMatchObject([
    "/api/account/locale",
    {
      method: "PATCH",
      body: JSON.stringify(locale),
      headers: { "X-CSRF-Token": active.csrfToken },
    },
  ]);
  await expect(first.updateLocale(active, value)).rejects.toMatchObject({
    code: "VERSION_CONFLICT",
  });
  expect(fetchApi).toHaveBeenCalledTimes(6);
});

test("deletion after 429 waits for explicit retry and leaves idempotency and receipt secrets to the BFF", async () => {
  vi.useFakeTimers();
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(failure(429, "RATE_LIMITED"))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(
      Response.json({ ...receipt, statusAvailable: true }, { status: 202 }),
    );
  const body = { currentPassword };
  await expect(first.requestDeletion(active, body)).rejects.toMatchObject({
    status: 429,
    retryAfterSeconds: 5,
  });
  vi.advanceTimersByTime(4999);
  await expect(first.requestDeletion(active, body)).rejects.toMatchObject({
    status: 429,
    retryAfterSeconds: 1,
  });
  expect(fetchApi).toHaveBeenCalledTimes(3);
  vi.advanceTimersByTime(1);
  await expect(first.requestDeletion(active, body)).resolves.toMatchObject({
    statusAvailable: true,
  });
  for (const start of [1, 4]) {
    const calls = fetchApi.mock.calls;
    expect(calls[start][0]).toBe("/api/account/deletion/prepare");
    expect(calls[start][1]?.body).toBeUndefined();
    expect(calls[start + 1][0]).toBe("/api/account/deletion/request");
    expect(calls[start + 1][1]?.body).toBe(JSON.stringify(body));
    expect(calls[start + 1][1]?.headers).toEqual({
      "Content-Type": "application/json",
      "X-CSRF-Token": active.csrfToken,
    });
  }
});

test("a throttled account cannot suppress another account's deletion or expose the first error", async () => {
  const { first, fetchApi } = tabs();
  const other = { ...active, csrfToken: "c".repeat(43) };
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(failure(429, "RATE_LIMITED"))
    .mockResolvedValueOnce(Response.json(other))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(
      Response.json({ ...receipt, statusAvailable: true }, { status: 202 }),
    );
  await expect(
    first.requestDeletion(active, { currentPassword }),
  ).rejects.toMatchObject({ status: 429, retryAfterSeconds: 5 });
  // Another tab signed out and established a different account in this browser.
  await expect(
    first.requestDeletion(other, { currentPassword: "another password" }),
  ).resolves.toMatchObject({ statusAvailable: true });
  expect(fetchApi.mock.calls.at(-1)?.[1]?.headers).toMatchObject({
    "X-CSRF-Token": other.csrfToken,
  });
});

test("the marker response and deletion command hold one lock across tabs", async () => {
  const { first, second, fetchApi } = tabs();
  let release!: (response: Response) => void;
  const delayedMarker = new Promise<Response>((resolve) => {
    release = resolve;
  });
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockReturnValueOnce(delayedMarker)
    .mockResolvedValueOnce(
      Response.json({ ...receipt, statusAvailable: true }, { status: 202 }),
    )
    .mockResolvedValueOnce(Response.json(anonymous));

  const sent = first.requestDeletion(active, { currentPassword });
  const stale = second.requestDeletion(active, { currentPassword });
  await vi.waitFor(() => expect(fetchApi).toHaveBeenCalledTimes(2));
  release(empty());
  await expect(sent).resolves.toMatchObject({ statusAvailable: true });
  await expect(stale).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/account/deletion/prepare",
    "/api/account/deletion/request",
    "/api/session",
  ]);
});

test("partial receipts keep the rate limit without blocking session reads", async () => {
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(
      Response.json(
        { receipts: [receipt], uncertain: true },
        { headers: { "Retry-After": "90" } },
      ),
    )
    .mockResolvedValueOnce(Response.json(anonymous));
  await expect(first.deletionStatus(anonymous)).resolves.toMatchObject({
    receipts: [{ deletionRequestId: receipt.deletionRequestId }],
    uncertain: true,
    retryAfterSeconds: 90,
  });
  await expect(first.deletionStatus(anonymous)).rejects.toMatchObject({
    status: 429,
  });
  await expect(first.read()).resolves.toEqual(anonymous);
  expect(fetchApi).toHaveBeenCalledTimes(3);
});

test("a delayed status renewal finishes before sign-in and a later stale lookup is blocked", async () => {
  const { first, second, fetchApi } = tabs();
  let release!: (response: Response) => void;
  const delayedRenewal = new Promise<Response>((resolve) => {
    release = resolve;
  });
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockReturnValueOnce(delayedRenewal)
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active));
  const reading = first.deletionStatus(anonymous);
  const signingIn = second.login(anonymous, browserLogin);
  const retry = first.deletionStatus(anonymous);
  await vi.waitFor(() => expect(fetchApi).toHaveBeenCalledTimes(2));
  release(Response.json({ receipts: [receipt], uncertain: false }));
  await expect(reading).resolves.toMatchObject({ uncertain: false });
  await expect(signingIn).resolves.toEqual(active);
  await expect(retry).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/deletion/status",
    "/api/session",
    "/api/login",
    "/api/session",
    "/api/session",
  ]);
});

test("account B's 503 never suppresses a receipt check for A after logout", async () => {
  const { first, second, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(failure(503, "UNAVAILABLE"))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(
      Response.json({ receipts: [receipt], uncertain: true }),
    );
  await expect(
    first.requestDeletion(active, { currentPassword }),
  ).rejects.toMatchObject({ status: 503 });
  const next = await second.logout(active);
  await expect(first.deletionStatus(next)).resolves.toMatchObject({
    receipts: [{ deletionRequestId: receipt.deletionRequestId }],
    uncertain: true,
  });
  expect(fetchApi.mock.calls.at(-1)).toMatchObject([
    "/api/deletion/status",
    { method: "POST", headers: { "X-CSRF-Token": anonymous.csrfToken } },
  ]);
  expect(fetchApi.mock.calls.at(-1)?.[1]?.body).toBeUndefined();
});

test.each(["session", "prepare", "reconcile"])(
  "deletion reports dispatch only after preparation when %s is unavailable",
  async (phase) => {
    const { first, fetchApi } = tabs();
    const dispatched = vi.fn();
    if (phase !== "session")
      fetchApi.mockResolvedValueOnce(Response.json(active));
    if (phase === "reconcile") {
      fetchApi
        .mockResolvedValueOnce(empty())
        .mockRejectedValueOnce(new TypeError("disconnected"));
    }
    fetchApi.mockResolvedValueOnce(failure(503, "SERVICE_UNAVAILABLE"));
    await expect(
      first.requestDeletion(active, { currentPassword }, dispatched),
    ).rejects.toMatchObject({ status: 503 });
    const sent = phase === "reconcile" ? 1 : 0;
    expect(dispatched).toHaveBeenCalledTimes(sent);
    expect(
      fetchApi.mock.calls.filter(
        ([path]) => path === "/api/account/deletion/request",
      ),
    ).toHaveLength(sent);
  },
);

test("a lost deletion response is reconciled with a read and an anonymous receipt lookup without replay", async () => {
  const { first, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(empty())
    .mockRejectedValueOnce(new TypeError("disconnected"))
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(
      Response.json({ receipts: [receipt], uncertain: false }),
    );
  await expect(
    first.requestDeletion(active, { currentPassword }),
  ).rejects.toMatchObject({ name: "FetchError" });
  await expect(first.deletionStatus(anonymous)).resolves.toMatchObject({
    uncertain: false,
  });
  expect(fetchApi.mock.calls.map(([path]) => path)).toEqual([
    "/api/session",
    "/api/account/deletion/prepare",
    "/api/account/deletion/request",
    "/api/session",
    "/api/session",
    "/api/deletion/status",
  ]);
});

test("no deletion request follows a lost marker response or a tab closed after prepare", async () => {
  const { first, second, fetchApi } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(active))
    .mockRejectedValueOnce(new Error("lost marker"))
    .mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json(active))
    .mockImplementationOnce(async () => {
      second.close();
      return empty();
    });
  await expect(
    first.requestDeletion(active, { currentPassword }),
  ).rejects.toMatchObject({ name: "FetchError" });
  await expect(
    second.requestDeletion(active, { currentPassword }),
  ).rejects.toThrow("closed");
  expect(
    fetchApi.mock.calls.some(
      ([path]) => path === "/api/account/deletion/request",
    ),
  ).toBe(false);
});

test("stale active proofs cannot operate on a different account or return its details", async () => {
  const { first, fetchApi, invalidate } = tabs();
  fetchApi.mockImplementation(async () =>
    Response.json({ ...active, csrfToken: "z".repeat(43) }),
  );
  await expect(first.account(active)).rejects.toBeInstanceOf(
    SessionChangedError,
  );
  await expect(
    first.changePassword(active, {
      currentPassword,
      newPassword: currentPassword + ".",
    }),
  ).rejects.toBeInstanceOf(SessionChangedError);
  await expect(
    first.requestDeletion(active, { currentPassword }),
  ).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual(
    Array(3).fill("/api/session"),
  );
  expect(invalidate).toHaveBeenCalledTimes(3);
});

test("owner activation cannot authorize a session or expose a server activation id", async () => {
  const { first, fetchApi, postMessage } = tabs();
  fetchApi
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(
      Response.json({
        totpUri: "otpauth://totp/test",
        expiresAt: challenge.expiresAt,
        activationId: "server-only",
      }),
    )
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(empty())
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(Response.json(anonymous))
    .mockResolvedValueOnce(failure(401, "SECOND_FACTOR_REQUIRED"));
  const setup = await first.startActivation(anonymous, {
    secret: "s".repeat(43),
    password: currentPassword,
  });
  expect(Object.keys(setup).sort()).toEqual(["expiresAt", "totpUri"]);
  await first.confirmActivation(anonymous, { code: "012345" });
  await expect(first.read()).resolves.toEqual(anonymous);
  await expect(
    first.login(anonymous, {
      login: "owner",
      password: currentPassword,
      secondFactor: "012345",
    }),
  ).rejects.toMatchObject({ status: 401, code: "SECOND_FACTOR_REQUIRED" });
  expect(fetchApi.mock.calls[3][1]?.body).toBe(
    JSON.stringify({ code: "012345" }),
  );
  expect(postMessage.mock.calls).toEqual([
    ["invalidate"],
    ["invalidate"],
    ["invalidate"],
  ]);
});

test("freshly signed-in users cannot see previous deletion receipts or activate an owner", async () => {
  const { first, fetchApi } = tabs();
  fetchApi.mockImplementation(async () => Response.json(active));
  await expect(first.deletionStatus(active)).rejects.toBeInstanceOf(
    SessionChangedError,
  );
  await expect(
    first.startActivation(active, {
      secret: "s".repeat(43),
      password: currentPassword,
    }),
  ).rejects.toBeInstanceOf(SessionChangedError);
  expect(fetchApi.mock.calls.map(([url]) => url)).toEqual([
    "/api/session",
    "/api/session",
  ]);
});
