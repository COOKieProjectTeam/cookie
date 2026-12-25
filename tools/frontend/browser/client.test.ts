import { expect, test, vi } from "vitest";
import {
  BrowserApi,
  Configuration,
  type BrowserSession,
} from "../../../build/generated/openapi/browser";

test("the browser transport keeps session requests on the page origin", async () => {
  const anonymous: BrowserSession = {
    authenticated: false,
    csrfToken: "a".repeat(43),
  };
  const active: BrowserSession = {
    authenticated: true,
    csrfToken: "b".repeat(43),
  };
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
  const browserLogin = { email: "demo@example.invalid", password: "synthetic" };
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
