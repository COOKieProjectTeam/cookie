import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { chromium } from "@playwright/test";
import { build } from "vite";

// Only the empty HTML document is synthetic. Requests use the generated client,
// real Chromium cookie handling, Caddy, the two running BFFs and PostgreSQL.
test(
  "one login per browser intent and independent HTTPS origins",
  { timeout: 60000 },
  async (t) => {
    const bundle = await build({
      configFile: false,
      logLevel: "error",
      build: {
        write: false,
        lib: {
          entry: "tools/frontend/browser/session.ts",
          formats: ["iife"],
          name: "Ritoma",
        },
      },
    });
    const script = [bundle]
      .flat()
      .flatMap((b) => b.output)
      .find((file) => file.type === "chunk").code;
    const fixture = await readFile(
      ".cache/web-bff/site-api.credentials",
      "ascii",
    );
    const password = /^COOKIE_WEB_BFF_DEMO_PASSWORD=(.+)$/m.exec(fixture)?.[1];
    assert.ok(password);
    const browser = await chromium.launch();
    t.after(() => browser.close());
    // Only for the disposable context with Caddy's local CA. smoke.py verifies TLS separately.
    const context = await browser.newContext({ ignoreHTTPSErrors: true });
    async function tab(host) {
      const page = await context.newPage();
      const url = "https://" + host + ".localhost:8443/tabs";
      await page.route(url, (route) =>
        route.fulfill({
          contentType: "text/html",
          body: "<main>Session test</main>",
        }),
      );
      await page.goto(url);
      await page.addScriptTag({ content: script });
      await page.evaluate(() => {
        globalThis.client = globalThis.Ritoma.createBrowserSessionClient();
      });
      return page;
    }
    const a = await tab("site"),
      b = await tab("site"),
      admin = await tab("admin");
    async function read(page) {
      return page.evaluate(async () => {
        globalThis.snapshot = await globalThis.client.read();
        return globalThis.snapshot.authenticated;
      });
    }
    async function login(page) {
      return page.evaluate(async (password) => {
        try {
          globalThis.snapshot = await globalThis.client.login(
            globalThis.snapshot,
            { email: "demo@example.invalid", password },
          );
          return globalThis.snapshot.authenticated;
        } catch (error) {
          return error.name;
        }
      }, password);
    }
    async function logout(page) {
      return page.evaluate(async () => {
        try {
          globalThis.snapshot = await globalThis.client.logout(
            globalThis.snapshot,
          );
          return globalThis.snapshot.authenticated;
        } catch (error) {
          return error.name;
        }
      });
    }
    assert.deepEqual(await Promise.all([read(a), read(b)]), [false, false]);
    let sent = 0;
    context.on("request", (r) => {
      if (r.url().endsWith("/api/login")) sent++;
    });
    const result = await Promise.all([login(a), login(b)]);
    assert.ok(result.includes(true) && result.includes("SessionChangedError"));
    assert.equal(sent, 1);
    assert.equal(await read(admin), false);
    assert.equal(await read(a), true);
    assert.equal(await read(b), true);
    assert.equal(await logout(a), false);
    assert.equal(await login(a), true);
    assert.equal(await logout(b), "SessionChangedError");
    assert.equal(await read(b), true);
    // Simulate the other tab getting a new session before the old logout
    // has returned to the calling code. The response must never clear cookies.
    const response = b.waitForResponse((r) => r.url().endsWith("/api/logout"));
    await b.evaluate(() => {
      const realFetch = globalThis.fetch;
      const delivery = Promise.withResolvers();
      globalThis.deliver = delivery.resolve;
      globalThis.fetch = async (...args) => {
        const result = await realFetch(...args);
        await delivery.promise;
        return result;
      };
      globalThis.pending = globalThis
        .fetch("/api/logout", {
          method: "POST",
          headers: { "X-CSRF-Token": globalThis.snapshot.csrfToken },
        })
        .then((r) => r.status);
    });
    const old = await response;
    assert.equal(old.status(), 204);
    assert.equal((await old.headerValues("set-cookie")).length, 0);
    assert.equal(await read(a), false);
    assert.equal(await login(a), true);
    assert.equal(
      await b.evaluate(() => {
        globalThis.deliver();
        return globalThis.pending;
      }),
      204,
    );
    assert.equal(await read(b), true);
    assert.equal(await logout(a), false);
    assert.equal(await read(b), false);
    assert.equal(await read(admin), false);

    // Close the writing tab after Chromium installs cookies but before JS
    // acknowledges the login. The surviving tab must acquire the lock, confirm
    // the same login and be able to revoke it without resending the password.
    const closing = await tab("site");
    assert.equal(await read(closing), false);
    const before = sent;
    await closing.evaluate(() => {
      const realFetch = globalThis.fetch;
      globalThis.fetch = async (...args) => {
        const result = await realFetch(...args);
        if (result.url.endsWith("/api/login") && result.ok) {
          globalThis.installed = true;
          await new Promise(() => {});
        }
        return result;
      };
    });
    const interrupted = login(closing).catch(() => undefined);
    await closing.waitForFunction(() => globalThis.installed, null, {
      timeout: 10000,
    });
    await closing.close();
    await interrupted;
    assert.equal(await read(a), true);
    assert.equal(sent, before + 1);
    assert.equal(await logout(a), false);
    assert.equal(await read(admin), false);
  },
);
