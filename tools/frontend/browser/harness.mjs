import { chromium } from "@playwright/test";
import { build } from "vite";

// Only the blank document is synthetic. Requests go to the gateway and real backends.
export async function browserHarness(t) {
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

  const browser = await chromium.launch();
  t.after(() => browser.close());
  // Disposable contexts only, Caddy's local CA. smoke.py checks TLS separately.
  function context() {
    return browser.newContext({ ignoreHTTPSErrors: true });
  }
  async function tab(context, host) {
    const page = await context.newPage();
    const url = "https://" + host + ".localhost:8443/tabs";
    await page.route(url, (route) =>
      route.fulfill({
        contentType: "text/html",
        body: "<!doctype html><title>BFF test</title>",
      }),
    );
    await page.goto(url);
    await page.addScriptTag({ content: script });
    await page.evaluate(() => {
      globalThis.client = globalThis.Ritoma.createBrowserSessionClient();
    });
    return page;
  }
  return { context, tab };
}
