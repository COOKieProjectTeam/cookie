import assert from "node:assert/strict";
import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { AxeBuilder } from "@axe-core/playwright";
import { browserHarness } from "./harness.mjs";
import {
  freshAddress,
  freshPassword,
  otp,
  submit,
  verification,
} from "./live-fixtures.mjs";

const site = "https://site.localhost:8443";
const admin = "https://admin.localhost:8443";
const field = (page, name) =>
  page.locator('input[name="' + name + '"]:visible');
const send = (page) =>
  page.locator('form button[type="submit"]:visible').first().click();
const signOut = (page) => page.getByRole("button", { name: /^Выйти$/ }).click();
const pathFor = (action) =>
  action === "signup" ? "/api/signup" : "/api/password/reset";

// No Playwright Test traces, videos, report attachments or assertion payloads
// for real forms. Errors from Playwright may contain links or filled values.
async function post(page, path, status, click = () => send(page)) {
  const [response] = await Promise.all([
    page.waitForResponse(
      (r) => r.url() === site + path && r.request().method() === "POST",
    ),
    click(),
  ]);
  if (response.status() !== status)
    throw new CheckFailed(path + " returned " + response.status());
  if (path === "/api/logout" && status === 204)
    await page.waitForURL(site + "/");
  return response;
}

async function start(page, action, email) {
  await page.goto(
    site + (action === "signup" ? "/signup" : "/forgot-password"),
  );
  await field(page, "email").fill(email);
  const response = await post(page, pathFor(action) + "/start", 202);
  const { challengeId } = await response.json();
  await field(page, "code").waitFor();
  const link = await verification(email, action, challengeId, true);
  return {
    link,
    code: new URLSearchParams(new URL(link).hash.slice(1)).get("code"),
  };
}

async function openLink(page, link) {
  const writes = [];
  const count = (request) => {
    if (request.method() !== "GET") writes.push(request.method());
  };
  page.on("request", count);
  await page.goto(link);
  await field(page, "newPassword").waitFor();
  assert.equal(await field(page, "code").getAttribute("value"), null);
  assert.ok(page.url() === site + "/verify-email");
  assert.ok(
    await page.evaluate(
      () => !JSON.stringify(globalThis.history.state).includes("challengeId"),
    ),
  );
  page.off("request", count);
  assert.equal(writes.length, 0);
}

async function fillPassword(page, password) {
  await field(page, "newPassword").fill(password);
  const confirm = field(page, "confirmPassword");
  if (await confirm.count()) await confirm.fill(password);
}

async function complete(page, action, password, code, status = 204) {
  if (code !== undefined) await field(page, "code").fill(code);
  await fillPassword(page, password);
  const response = await post(page, pathFor(action) + "/complete", status);
  if (status === 204) await page.waitForURL(site + "/login");
  else return (await response.json()).code;
}

async function account(page, email) {
  await page.waitForURL(site + "/account");
  await page.getByText(email, { exact: true }).waitFor();
}

async function login(page, email, password, factor, status) {
  await page.goto(site + "/login");
  await field(page, "email").fill(email);
  await field(page, "password").fill(password);
  const response = await post(page, "/api/login", factor || status ? 401 : 200);
  if (status) return;
  if (factor) {
    assert.equal((await response.json()).code, "SECOND_FACTOR_REQUIRED");
    await field(page, "secondFactor").waitFor();
    if (factor.length > 6)
      await page
        .getByRole("button", { name: "Использовать резервный код" })
        .click();
    await field(page, "secondFactor").fill(factor);
    await post(page, "/api/login", 200);
  }
  await account(page, email);
}

class CheckFailed extends Error {}

async function audit(page) {
  const { violations } = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  if (violations.length)
    throw new CheckFailed("axe: " + violations.map((v) => v.id).join(", "));
}

test(
  "built site uses the live HTTPS gateway, sessions and Mailpit",
  { timeout: 300000 },
  async (t) => {
    const harness = await browserHarness(t);
    const primary = await harness.context();
    const other = await harness.context();
    const main = await primary.newPage();
    const second = await primary.newPage();
    const independent = await other.newPage();
    const faults = [];
    for (const page of [main, second, independent]) {
      page.setDefaultTimeout(12000);
      page.on("pageerror", () => faults.push("page error"));
      page.on("request", (request) => {
        const url = new URL(request.url());
        if (
          url.pathname.startsWith("/api/") &&
          (url.origin !== site || url.search || request.headers().authorization)
        )
          faults.push("unexpected API destination or credentials");
      });
    }
    await independent.setViewportSize({ width: 390, height: 844 });

    let step = "gateway routes";
    try {
      // Resolve *.localhost inside Chromium, including on Windows where
      // Node's APIRequestContext may not resolve these loopback names.
      const probe = await primary.newPage();
      await probe.goto(site + "/");
      for (const [url, method] of [
        [site + "/api", "GET"],
        [site + "/api/unknown", "GET"],
        [site + "/api/session", "POST"],
        [site + "/api/login", "GET"],
        [site + "/api/activation/start", "POST"],
        [site + "/assets/missing.js", "GET"],
        [admin + "/api/account", "GET"],
        [admin + "/verify-email", "GET"],
      ]) {
        step = method + " " + url;
        const status = url.startsWith(admin)
          ? (await probe.goto(url))?.status()
          : await probe.evaluate(
              async (args) =>
                (await fetch(args.url, { method: args.method })).status,
              { url, method },
            );
        assert.equal(status, 404);
      }
      await probe.close();
      const email = freshAddress();
      const password = freshPassword();
      step = "registration by manual code";
      const receipt = await start(main, "signup", email);
      await audit(main);
      const wrong = receipt.code === "000000" ? "000001" : "000000";
      assert.equal(
        await complete(main, "signup", password, wrong, 400),
        "INVALID_VERIFICATION_TOKEN",
      );
      await complete(main, "signup", password, receipt.code);
      await field(main, "email").waitFor();
      await audit(main);
      step = "consumed registration link";
      await openLink(independent, receipt.link);
      assert.equal(
        await complete(independent, "signup", password, undefined, 400),
        "INVALID_VERIFICATION_TOKEN",
      );
      step = "first login and second tab";
      await login(main, email, password);
      await main.reload();
      await account(main, email);
      await audit(main);
      await second.goto(site + "/account");
      await account(second, email);
      step = "registration link while already signed in";
      await second.goto(receipt.link);
      await second.waitForURL(site + "/verify-email");
      await second.getByRole("button", { name: /Выйти/i }).waitFor();
      await second.goto(site + "/account");
      await account(second, email);

      step = "manual reset and remote session revocation";
      const reset = await start(independent, "reset", email);
      const newPassword = freshPassword();
      await complete(independent, "reset", newPassword, reset.code);
      await main.reload();
      await field(main, "email").waitFor();
      await login(independent, email, password, undefined, 401);
      await login(main, email, newPassword);
      await second.goto(site + "/account");
      await account(second, email);
      step = "cross-tab logout and browser history";
      await post(main, "/api/logout", 204, () => signOut(main));
      await field(second, "email").waitFor();
      await main.goBack();
      assert.equal(await main.getByText(email, { exact: true }).count(), 0);

      step = "registration link in a fresh browser context";
      const another = freshAddress();
      const initial = freshPassword();
      const invite = await start(main, "signup", another);
      await openLink(independent, invite.link);
      await complete(independent, "signup", initial);
      await login(main, another, initial);
      await second.goto(site + "/account");
      await account(second, another);
      assert.equal(await second.getByText(email, { exact: true }).count(), 0);

      step = "enroll a local test authenticator";
      // Only enrollment is fixture setup. Every login/reset uses the actual UI.
      const setup = await harness.tab(primary, "site");
      const { provisioningUri } = await submit(setup, "setupTwoFactor", {
        currentPassword: initial,
      });
      const enrolled = otp(provisioningUri);
      const { recoveryCodes } = await submit(setup, "confirmTwoFactor", {
        currentPassword: initial,
        secondFactor: enrolled.code,
      });
      await setup.close();
      step = "password reset with second factor and browser link";
      const protectedReset = await start(independent, "reset", another);
      await post(main, "/api/logout", 204, () => signOut(main));
      await openLink(main, protectedReset.link);
      const changed = freshPassword();
      assert.equal(
        await complete(main, "reset", changed, undefined, 401),
        "SECOND_FACTOR_REQUIRED",
      );
      await field(main, "secondFactor").waitFor();
      await main
        .getByRole("button", { name: "Использовать резервный код" })
        .click();
      await field(main, "secondFactor").fill(recoveryCodes[0]);
      await post(main, "/api/password/reset/complete", 204);
      await main.waitForURL(site + "/login");
      step = "login with fresh TOTP";
      await sleep(Math.max(0, (enrolled.step + 1) * 30000 + 500 - Date.now()));
      if (Date.now() % 30000 > 26000) await sleep(4200);
      await login(main, another, changed, otp(provisioningUri).code);
      await post(main, "/api/logout", 204, () => signOut(main));
      step = "login with unused recovery code";
      await login(main, another, changed, recoveryCodes[1]);
      await post(main, "/api/logout", 204, () => signOut(main));
      step = "private data and page errors";
      for (const page of [main, second, independent]) {
        assert.ok(
          await page.evaluate(
            async () =>
              !globalThis.document.cookie &&
              !localStorage.length &&
              !(await globalThis.indexedDB.databases()).length &&
              Object.keys(sessionStorage).every(
                (key) => key === "react-router-scroll-positions",
              ),
          ),
        );
      }
      assert.equal(faults.length, 0);
    } catch (error) {
      const details =
        error instanceof CheckFailed
          ? error.message
          : error?.name === "TimeoutError"
            ? "timeout"
            : "assertion";
      assert.fail(
        "Live form acceptance failed at " + step + " (" + details + ")",
      );
    }
  },
);
