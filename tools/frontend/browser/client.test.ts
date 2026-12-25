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
