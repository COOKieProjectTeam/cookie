import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { AxeBuilder } from "@axe-core/playwright";
import { chromium } from "@playwright/test";
import { provisionOwner } from "../../../backend/services/web_bff/ops/live-control.mjs";
import { freshPassword, otp } from "./live-fixtures.mjs";

const origin = "https://admin.localhost:8443";
const field = (page, name) =>
  page.locator('input[name="' + name + '"]:visible');
const active = (page) =>
  page.getByRole("button", { name: "Выйти", exact: true }).waitFor();
const guest = (page) => field(page, "login").waitFor();
function check(ok) {
  if (!ok) throw new Error("Unexpected admin state");
}

async function post(page, path, status) {
  const [response] = await Promise.all([
    page.waitForResponse(
      (r) => r.url() === origin + path && r.request().method() === "POST",
    ),
    page.getByRole("button").and(page.locator('[type="submit"]')).click(),
  ]);
  check(response.status() === status);
}

async function audit(page) {
  const { violations } = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  check(violations.length === 0);
  check(
    await page.evaluate(
      () =>
        globalThis.document.documentElement.scrollWidth <=
        globalThis.innerWidth,
    ),
  );
}

async function start(page, owner, status) {
  await page.goto(origin + "/activate");
  await field(page, "secret").fill(owner.secret);
  await field(page, "password").fill(owner.password);
  await field(page, "confirmPassword").fill(owner.password);
  await post(page, "/api/activation/start", status);
}

async function login(page, owner, code, status) {
  await field(page, "login").fill(owner.login);
  await field(page, "password").fill(owner.password);
  await field(page, "secondFactor").fill(code);
  await post(page, "/api/login", status);
  if (status === 401) await page.getByRole("alert").waitFor();
  else await active(page);
}

async function activate(page, slot) {
  const owner = { ...provisionOwner(slot), password: freshPassword() };
  await start(page, owner, 200);
  await field(page, "code").waitFor();
  const key = await page.locator("code").innerText();
  check(/^[A-Z2-7]{32}$/.test(key));
  // The authenticator consumes only the manual key shown by the form.
  const next = () => otp("otpauth://totp/local?secret=" + key);
  const enrolled = next();
  await field(page, "code").fill(enrolled.code);
  await post(page, "/api/activation/confirm", 204);
  await page.getByRole("heading", { name: "Доступ активирован" }).waitFor();
  check(!(await page.content()).includes(key));
  await page.getByRole("link", { name: "Перейти ко входу" }).click();
  await guest(page);
  await login(page, owner, enrolled.code, 401);
  return { owner, next, step: enrolled.step };
}

// No Playwright Test reporters, tracing, attachment output, or credential
// arguments. Never forward a locator, assertion diff or upstream diagnostic.
test(
  "built admin forms for both disposable owners",
  { timeout: 180000 },
  async () => {
    if (process.env.DEBUG || process.env.PWDEBUG)
      throw new Error("Disable debug logging for live owner acceptance");
    const browser = await chromium.launch();
    let stage = "admin gateway";
    try {
      const faults = [];
      const context = async (width) => {
        const ctx = await browser.newContext({
          ignoreHTTPSErrors: true,
          viewport: { width, height: 900 },
        });
        ctx.setDefaultTimeout(15000);
        ctx.on("page", (page) =>
          page.on("pageerror", () => faults.push("page")),
        );
        ctx.on("request", (request) => {
          const url = new URL(request.url());
          if (
            url.origin !== origin ||
            url.search ||
            url.hash ||
            request.headers().authorization
          )
            faults.push("unexpected request");
        });
        return ctx;
      };
      const primary = await context(1440);
      const other = await context(390);
      const first = await primary.newPage();
      const second = await other.newPage();
      const sibling = await primary.newPage();
      // Resolve the local HTTPS name in Chromium, including on Windows.
      await sibling.goto(origin + "/");
      await guest(sibling);
      for (const [path, method] of [
        ["/api", "GET"],
        ["/api/account", "GET"],
        ["/api/unknown", "GET"],
        ["/api/login", "GET"],
        ["/api/activation/start", "GET"],
        ["/api/session", "POST"],
        ["/api/signup/start", "POST"],
        ["/activate", "POST"],
        ["/verify-email", "GET"],
        ["/assets/missing.js", "GET"],
      ]) {
        stage = method + " " + path;
        const rejected = await sibling.evaluate(
          async (request) => {
            const response = await fetch(request.path, {
              method: request.method,
            });
            return (
              response.status === 404 &&
              !response.headers.get("content-type")?.includes("text/html")
            );
          },
          { path, method },
        );
        check(rejected);
      }
      stage = "guest forms and accessibility";
      await first.goto(origin + "/login");
      await guest(first);
      await audit(first);
      await second.goto(origin + "/activate");
      await field(second, "secret").waitFor();
      await audit(second);

      stage = "first owner enrollment and separate login";
      const one = await activate(first, 1);
      stage = "single use of activation secret";
      await start(second, one.owner, 401);
      await second.getByRole("alert").waitFor();
      stage = "second owner enrollment and separate login";
      const two = await activate(second, 2);
      await sleep(
        Math.max(
          0,
          (Math.max(one.step, two.step) + 1) * 30000 + 500 - Date.now(),
        ),
      );
      stage = "fresh codes and tab synchronization";
      await login(first, one.owner, one.next().code, 200);
      await active(sibling);
      await guest(second);
      await login(second, two.owner, two.next().code, 200);
      await first.reload();
      await active(first);
      await second.reload();
      await active(second);

      stage = "independent server recovery";
      provisionOwner(2);
      await second.reload();
      await guest(second);
      await first.reload();
      await active(first);
      stage = "logout across tabs";
      await post(first, "/api/logout", 204);
      await guest(first);
      await guest(sibling);
      await sibling.reload();
      await guest(sibling);

      stage = "storage and origin isolation";
      for (const page of [first, sibling, second]) {
        check(
          await page.evaluate(
            async () =>
              !globalThis.document.cookie &&
              !localStorage.length &&
              !(await globalThis.indexedDB.databases()).length &&
              !sessionStorage.length,
          ),
        );
      }
      check(faults.length === 0);
    } catch {
      throw new Error("Admin acceptance failed at " + stage);
    } finally {
      await browser.close();
    }
  },
);
