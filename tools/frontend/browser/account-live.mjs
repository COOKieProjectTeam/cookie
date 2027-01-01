import assert from "node:assert/strict";
import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { AxeBuilder } from "@axe-core/playwright";
import { browserHarness } from "./harness.mjs";
import {
  freshAddress,
  freshPassword,
  otp,
  submit as fixture,
  verification,
} from "./live-fixtures.mjs";

const origin = "https://site.localhost:8443";
const account = "/api/account";
const locale = account + "/locale";
const emailChange = account + "/email/change/";
const twoFactor = account + "/2fa/";
const button = (page, name) => page.getByRole("button", { name, exact: true });
const click = (page, name) => button(page, name).click();
const fill = (page, name, value) =>
  page.locator('input[name="' + name + '"]:visible').fill(value);
const openFactor = (page) => click(page, "Двухфакторная аутентификация");

async function submit(page, name, path, status, method = "POST") {
  const [response] = await Promise.all([
    page.waitForResponse(
      (r) => r.url() === origin + path && r.request().method() === method,
    ),
    click(page, name),
  ]);
  assert.equal(response.status(), status);
  return response;
}

// Only create the disposable users through the existing coordinator fixture.
// Login and every account operation go through the built site.
async function register(harness, context, email, password) {
  const setup = await harness.tab(context, "site");
  try {
    const { challengeId } = await fixture(setup, "startSignup", {
      email,
      locale: "ru",
    });
    const code = await verification(email, "signup", challengeId);
    await fixture(setup, "completeSignup", {
      challengeId,
      code,
      newPassword: password,
    });
  } finally {
    await setup.close();
  }
}

async function proof(page, password, recovery) {
  await fill(page, "currentPassword", password);
  if (recovery) {
    await click(page, "Использовать резервный код");
    await fill(page, "secondFactor", recovery);
  }
}

async function login(page, email, password, recovery) {
  await page.goto(origin + "/login");
  await fill(page, "email", email);
  await fill(page, "password", password);
  await submit(page, "Войти", "/api/login", recovery ? 401 : 200);
  if (recovery) {
    await click(page, "Использовать резервный код");
    await fill(page, "secondFactor", recovery);
    await submit(page, "Войти", "/api/login", 200);
  }
  await page.waitForURL(origin + "/account");
  await page.getByText(email, { exact: true }).waitFor();
}

async function denied(page) {
  await page.goto(origin + "/account");
  await page.waitForURL(origin + "/login");
  await button(page, "Войти").waitFor();
}

async function logout(page) {
  await submit(page, "Выйти", "/api/logout", 204);
  await page.waitForURL(
    (url) => url.origin === origin && ["/", "/login"].includes(url.pathname),
  );
  await denied(page);
}

async function audit(page) {
  assert.ok(
    await page.evaluate(
      () =>
        globalThis.document.documentElement.scrollWidth <=
        globalThis.innerWidth,
    ),
  );
  const { violations } = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  assert.equal(violations.length, 0);
}

async function startChange(page, email, password, status = 202) {
  await fill(page, "email", email);
  await proof(page, password);
  return submit(page, "Запросить код", emailChange + "start", status);
}

async function readCodes(page) {
  const codes = page
    .getByRole("list", { name: "Резервные коды" })
    .locator("code");
  await codes.last().waitFor();
  const values = await codes.allTextContents();
  assert.equal(new Set(values).size, 10);
  await click(page, "Закрыть коды");
  assert.equal(await codes.count(), 0);
  return values;
}

// Use the built pages and real coordinator throughout. No Playwright Test
// reporter, screenshots, traces, video, page logs or raw assertion text.
test(
  "account settings and deletion receipt through the live site",
  { timeout: 300000 },
  async (t) => {
    const harness = await browserHarness(t);
    const primary = await harness.context();
    const other = await harness.context();
    const main = await primary.newPage();
    const second = await primary.newPage();
    const independent = await other.newPage();
    let errors = 0;
    let deletions = 0;
    for (const page of [main, second, independent]) {
      page.setDefaultTimeout(15000);
      page.on("pageerror", () => errors++);
      page.on("request", (request) => {
        const url = new URL(request.url());
        if (
          url.pathname.startsWith("/api/") &&
          (url.origin !== origin ||
            url.search ||
            request.headers().authorization)
        )
          errors++;
        if (url.pathname === "/api/account/deletion/request") deletions++;
      });
    }
    await main.setViewportSize({ width: 390, height: 844 });
    await independent.setViewportSize({ width: 1440, height: 940 });
    let step = "registration";
    try {
      const email = freshAddress();
      const next = freshAddress();
      const password = freshPassword();
      const replacement = freshPassword();
      await register(harness, primary, email, password);
      await login(main, email, password);
      await login(independent, email, password);

      step = "explicit initial locale and competing profile version";
      // Independent context keeps its original version across the other write.
      await click(independent, "Язык");
      await independent.getByLabel("Язык аккаунта").waitFor();
      await click(main, "Язык");
      const saved = await submit(main, "Сохранить язык", locale, 200, "PATCH");
      const { version } = await saved.json();
      await main.getByText("Язык сохранён.").waitFor();
      await independent.getByLabel("Язык аккаунта").selectOption("en");
      await submit(independent, "Сохранить язык", locale, 409, "PATCH");
      await independent.getByText(/Язык уже изменился/).waitFor();
      await independent.getByLabel("Язык аккаунта").selectOption("en");
      const updated = await submit(
        independent,
        "Сохранить язык",
        locale,
        200,
        "PATCH",
      );
      assert.ok((await updated.json()).version > version);
      await main.reload();
      await click(main, "Язык");
      assert.equal(await main.getByLabel("Язык аккаунта").inputValue(), "en");

      step = "revoke one session then all sessions";
      for (const all of [false, true]) {
        await click(main, "Устройства и сеансы");
        await main.getByRole("radio", { name: /Текущий сеанс/ }).waitFor();
        await main
          .getByRole("radio", { name: all ? /Все сеансы/ : /Другой сеанс/ })
          .check();
        await proof(main, password);
        await audit(main);
        await submit(
          main,
          "Завершить выбранные сеансы",
          account + "/sessions/revoke",
          204,
        );
        await denied(independent);
        if (!all) {
          await main.getByText("Сеанс завершён.").waitFor();
          await login(independent, email, password);
          await main.reload();
        }
      }
      await main.waitForURL(origin + "/login");
      await login(main, email, password);
      await login(independent, email, password);

      step = "parallel change attempts and original session receipt";
      await second.goto(origin + "/account");
      await click(second, "Почта");
      await click(main, "Почта");
      const [started] = await Promise.all([
        startChange(main, next, password),
        startChange(second, freshAddress(), freshPassword(), 401),
      ]);
      const { challengeId } = await started.json();
      await second.getByText("Проверьте текущий пароль.").waitFor();
      await click(independent, "Почта");
      await independent.getByText(/нет запросов на смену почты/).waitFor();
      // Same recipient within a minute. Only the start action is limited.
      await startChange(main, next, password, 429);
      await main.getByRole("button", { name: /Запросить код через/ }).waitFor();
      await second.reload();
      await click(second, "Почта");
      assert.ok(
        (await second.getByLabel(/Запрос и срок/).inputValue()) === challengeId,
      );
      await fill(
        second,
        "code",
        await verification(next, "change", challengeId),
      );
      await submit(
        second,
        "Подтвердить новую почту",
        emailChange + "complete",
        204,
      );
      await main.waitForURL(origin + "/login");
      await second.getByText(/Войдите с новым адресом/).waitFor();
      await denied(independent);

      step = "enroll TOTP, revoke peers and cancel outstanding email change";
      await login(main, next, password);
      await login(independent, next, password);
      await click(main, "Почта");
      await startChange(main, freshAddress(), password);
      await main.getByLabel("Код из письма").waitFor();
      await openFactor(main);
      await proof(main, password);
      await submit(main, "Настроить 2FA", twoFactor + "setup", 200);
      const secret = await main.locator("code:visible").innerText();
      await proof(main, password);
      if (Date.now() % 30000 > 26000) await sleep(4200);
      await fill(
        main,
        "secondFactor",
        otp("otpauth://totp/Ritoma?secret=" + secret).code,
      );
      await submit(main, "Подключить 2FA", twoFactor + "confirm", 200);
      const initial = await readCodes(main);
      await denied(independent);
      await click(main, "Почта");
      await main.getByText(/нет запросов на смену почты/).waitFor();

      step = "rotate and reject an unused code from the previous set";
      await openFactor(main);
      await click(main, "Заменить резервные коды");
      await proof(main, password, initial[0]);
      await submit(
        main,
        "Получить новые коды",
        twoFactor + "recovery-codes",
        200,
      );
      const rotated = await readCodes(main);
      await click(main, "Отключить 2FA");
      await proof(main, password, initial[1]);
      await submit(main, "Подтвердить отключение", twoFactor + "disable", 401);
      await main
        .getByText(/Проверьте текущий пароль и второй фактор/)
        .waitFor();

      step = "known password change with second factor and remote logout";
      await login(independent, next, password, rotated[0]);
      await click(main, "Пароль");
      await fill(main, "newPassword", replacement);
      await proof(main, password, rotated[1]);
      await submit(main, "Сменить пароль", account + "/password/change", 204);
      await main.getByText(/Войдите с новым паролем/).waitFor();
      await denied(independent);
      await login(main, next, replacement, rotated[2]);

      step = "reject consumed recovery code, disable factor and sign in again";
      await openFactor(main);
      await click(main, "Отключить 2FA");
      await proof(main, replacement, rotated[2]);
      await submit(main, "Подтвердить отключение", twoFactor + "disable", 401);
      await main
        .getByText(/Проверьте текущий пароль и второй фактор/)
        .waitFor();
      await fill(main, "currentPassword", replacement);
      await fill(main, "secondFactor", rotated[3]);
      await submit(main, "Подтвердить отключение", twoFactor + "disable", 204);
      await button(main, "Настроить 2FA").waitFor();
      await logout(main);
      await login(main, next, replacement);

      step = "delete a separate disposable account";
      const disposable = freshAddress();
      const disposablePassword = freshPassword();
      await register(harness, other, disposable, disposablePassword);
      await login(independent, disposable, disposablePassword);
      await click(independent, "Удаление аккаунта");
      await proof(independent, disposablePassword);
      await independent.getByRole("checkbox").check();
      await audit(independent);
      const accepted = await submit(
        independent,
        "Удалить аккаунт",
        account + "/deletion/request",
        202,
      );
      const { deletionRequestId, statusAvailable } = await accepted.json();
      assert.ok(statusAvailable);
      await independent.getByText(/Запрос .* принят/).waitFor();

      step = "anonymous status after direct navigation and marker isolation";
      await denied(independent);
      await submit(
        independent,
        "Проверить статус удаления",
        "/api/deletion/status",
        200,
      );
      await independent
        .getByRole("listitem")
        .filter({ hasText: deletionRequestId })
        .waitFor();
      assert.equal(deletions, 1);
      await logout(main);
      await submit(
        main,
        "Проверить статус удаления",
        "/api/deletion/status",
        403,
      );
      await main.getByText(/В этом браузере нет квитанции/).waitFor();
      assert.equal(errors, 0);
    } catch {
      throw new Error("Live account forms failed at " + step);
    }
  },
);
