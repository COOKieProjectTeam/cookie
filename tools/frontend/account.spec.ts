import { expect, test, type Page, type Route } from "@playwright/test";
import { AxeBuilder } from "@axe-core/playwright";

const origin = "http://127.0.0.1:4173";
const challengeId = "9a513740-ebd8-4353-849e-051edb9f70fe";
const password = "example long test passphrase";
const email = "reader@example.com";
const code = "001234";
const expiresAt = () => new Date(Date.now() + 900000).toISOString();
const tokens = {
  accessToken: "example-access",
  accessTokenExpiresIn: 900,
  refreshToken: "r".repeat(43),
  refreshTokenExpiresIn: 3600,
};
const user = { id: challengeId, email };
const button = (page: Page, name: string) =>
  page.getByRole("button", { name, exact: true });
const post = (route: Route) => route.request().postDataJSON();
const path = (route: Route) =>
  new URL(route.request().url()).pathname.replace("/v1/auth/", "");
const noContent = (route: Route) => route.fulfill({ status: 204 });

async function signIn(page: Page) {
  await page.goto(origin);
  await page.getByLabel("Электронная почта").fill(email);
  await page.getByLabel("Пароль", { exact: true }).fill(password);
  await button(page, "Войти").click();
}

test("signup by email, resume after reload and enter a code from another device", async ({
  page,
}) => {
  let restricted = false;
  await page.route("**/v1/auth/**", (route) => {
    switch (path(route)) {
      case "config":
        return route.fulfill({ json: { russianDomainsOnly: restricted } });
      case "email/signup/start":
        expect(post(route)).toEqual({ email, locale: "en" });
        return route.fulfill({
          status: 202,
          json: { challengeId, expiresAt: expiresAt() },
        });
      case "email/signup/complete":
        expect(post(route)).toEqual({
          challengeId,
          code,
          newPassword: password,
        });
        return noContent(route);
      default:
        throw new Error("Unexpected request");
    }
  });
  await page.goto(origin);
  await button(page, "Создать аккаунт").click();
  await page.getByLabel("Электронная почта").fill(email);
  await page.getByLabel("Язык письма").selectOption("en");
  await button(page, "Получить код").click();
  await expect(page.getByLabel("Код из письма")).toBeVisible();
  await expect(
    page.getByRole("button", { name: /Новое письмо/ }),
  ).toBeDisabled();
  await page.reload();
  await button(page, "Ввести код из письма").click();
  await page.getByLabel("Код из письма").fill(code);
  await page.getByLabel("Новый пароль").fill(password);
  await button(page, "Завершить регистрацию").click();
  await expect(
    page.getByText("Аккаунт создан.", { exact: false }),
  ).toBeVisible();
  await expect(page.getByLabel("Электронная почта")).toHaveValue(email);
  restricted = true;
  await button(page, "Создать аккаунт").click();
  await expect(page.getByText(/только домены/)).toBeVisible();
});

test("reset link is scrubbed, does not auto-submit, accepts recovery code and honours Retry-After", async ({
  page,
}) => {
  let calls = 0;
  const secondFactor = "ab01".repeat(8);
  await page.route("**/v1/auth/password/reset/complete", (route) => {
    calls++;
    if (calls === 1)
      return route.fulfill({
        status: 429,
        headers: { "Retry-After": "1" },
        json: { code: "RATE_LIMITED" },
      });
    if (calls === 2)
      return route.fulfill({
        status: 401,
        json: { code: "SECOND_FACTOR_REQUIRED" },
      });
    expect(post(route)).toEqual({
      challengeId,
      code,
      newPassword: password,
      secondFactor,
    });
    return noContent(route);
  });
  const response = await page.goto(
    origin +
      "/verify#action=reset&challengeId=" +
      challengeId +
      "&code=" +
      code,
  );
  expect(await response?.text()).not.toContain(challengeId);
  await expect(page.getByLabel("Код из письма")).toHaveValue(code);
  expect(new URL(page.url()).hash).toBe("");
  expect(calls).toBe(0);
  await page.getByLabel("Новый пароль").fill(password);
  await button(page, "Сменить пароль").click();
  await expect(
    page.getByRole("button", { name: /Повторить через/ }),
  ).toBeDisabled();
  await button(page, "Сменить пароль").click();
  await page.getByLabel("Код из приложения").fill(secondFactor);
  await button(page, "Сменить пароль").click();
  await expect(page.getByText(/Пароль изменён/)).toBeVisible();
  expect(calls).toBe(3);
});

test("one encrypted session across tabs, explicit 2FA and logout", async ({
  page,
  context,
}) => {
  const other = await context.newPage();
  let release!: () => void;
  const pending = new Promise<void>((resolve) => {
    release = resolve;
  });
  let loginCount = 0;
  await context.route("**/v1/auth/**", (route) => {
    switch (path(route)) {
      case "email/login":
        loginCount++;
        if (loginCount === 1)
          return route.fulfill({
            status: 401,
            json: { code: "SECOND_FACTOR_REQUIRED" },
          });
        expect(post(route).secondFactor).toEqual("012345");
        return route.fulfill({ json: { ...tokens, user } });
      case "account":
        expect(route.request().headers().authorization).toEqual(
          "Bearer " + tokens.accessToken,
        );
        return route.fulfill({ json: { ...user, twoFactorEnabled: true } });
      case "logout":
        expect(post(route)).toEqual({ refreshToken: tokens.refreshToken });
        return pending.then(() => noContent(route));
      default:
        throw new Error("Unexpected request");
    }
  });
  await other.goto(origin);
  await expect(button(other, "Войти")).toBeVisible();
  await signIn(page);
  await page.getByLabel("Код из приложения").fill("012345");
  await button(page, "Войти").click();
  await expect(button(page, "Выйти из аккаунта")).toBeVisible();
  await expect(button(other, "Выйти из аккаунта")).toBeVisible();
  expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain(
    tokens.refreshToken,
  );
  const audit = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  expect(audit.violations).toEqual([]);
  await button(page, "Выйти из аккаунта").click();
  await expect(button(other, "Войти")).toBeVisible();
  await expect(button(page, "Войти")).toBeVisible();
  await expect(page.getByText(email)).toHaveCount(0);
  await expect(page.getByText(/Ждём подтверждения/)).toBeVisible();
  release();
  await expect(page.getByText("Вы вышли из аккаунта.")).toBeVisible();
});

test("recover a lost refresh response with the same predecessor and idempotency key", async ({
  page,
}) => {
  const keys: string[] = [];
  await page.route("**/v1/auth/**", (route) => {
    switch (path(route)) {
      case "email/login":
        return route.fulfill({
          json: { ...tokens, accessTokenExpiresIn: 5, user },
        });
      case "account":
        expect(route.request().headers().authorization).toBe(
          "Bearer next-access",
        );
        return route.fulfill({ json: { ...user, twoFactorEnabled: false } });
      case "refresh":
        keys.push(route.request().headers()["idempotency-key"] ?? "");
        expect(post(route).refreshToken).toBe(tokens.refreshToken);
        if (keys.length === 1) return route.abort("connectionreset");
        return route.fulfill({
          json: {
            ...tokens,
            accessToken: "next-access",
            refreshToken: "s".repeat(43),
          },
        });
      default:
        throw new Error("Unexpected request");
    }
  });
  await signIn(page);
  await expect(button(page, "Повторить")).toBeVisible();
  await page.reload();
  await expect(button(page, "Выйти из аккаунта")).toBeVisible();
  await expect(page.getByText(email)).toBeVisible();
  expect(keys).toHaveLength(2);
  expect(keys[0]).toHaveLength(36);
  expect(keys[0]).toBe(keys[1]);
});

async function account(page: Page) {
  await page.route("**/v1/auth/email/login", (route) =>
    route.fulfill({ json: { ...tokens, user } }),
  );
  await page.route("**/v1/auth/account", (route) =>
    route.fulfill({ json: { ...user, twoFactorEnabled: false } }),
  );
  await signIn(page);
  await expect(page.getByText(email)).toBeVisible();
}

test("enrol authenticator, recover from wrong code, rotate and disable", async ({
  page,
}) => {
  const first = "ab".repeat(16);
  const next = "cd".repeat(16);
  let enabled = false;
  await page.route("**/v1/auth/**", (route) => {
    switch (path(route)) {
      case "email/login":
        return route.fulfill({ json: { ...tokens, user } });
      case "account":
        return route.fulfill({ json: { ...user, twoFactorEnabled: enabled } });
      case "config":
        return route.fulfill({ json: { russianDomainsOnly: false } });
      case "email/change/start":
        return route.fulfill({
          status: 202,
          json: { challengeId, expiresAt: expiresAt() },
        });
      case "two-factor/setup":
        expect(post(route)).toEqual({ currentPassword: password });
        return route.fulfill({
          json: {
            secret: "EXAMPLEKEY",
            expiresAt: expiresAt(),
            provisioningUri: "otpauth://totp/example",
          },
        });
      case "two-factor/confirm":
        if (post(route).secondFactor !== "123456")
          return route.fulfill({
            status: 401,
            json: { code: "SECOND_FACTOR_REQUIRED" },
          });
        enabled = true;
        return route.fulfill({ json: { recoveryCodes: [first] } });
      case "two-factor/recovery-codes":
        expect(post(route)).toEqual({
          currentPassword: password,
          secondFactor: first,
        });
        return route.fulfill({ json: { recoveryCodes: [next] } });
      case "two-factor/disable":
        expect(post(route)).toEqual({
          currentPassword: password,
          secondFactor: next,
        });
        enabled = false;
        return noContent(route);
      default:
        throw new Error("Unexpected request");
    }
  });
  await signIn(page);
  const settings = page.getByRole("button", { name: /Двухфакторная защита/ });
  const current = page.getByLabel("Текущий пароль");
  const factor = page.getByLabel("Код из приложения");
  const pending = button(page, "Подтвердить новую почту");
  await button(page, "Сменить почту").click();
  await page.getByLabel("Новая почта").fill("next@example.com");
  await current.fill(password);
  await button(page, "Получить код").click();
  await expect(page.getByLabel("Код из письма")).toBeVisible();
  await button(page, "К аккаунту").click();
  await expect(pending).toBeVisible();
  await expect(settings).toContainText("Выключена");
  await settings.click();
  await expect(
    page.getByText(/Защиту можно включить по желанию/),
  ).toBeVisible();
  await current.fill(password);
  await button(page, "Получить ключ").click();
  await expect(page.getByText("EXAMPLEKEY")).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "Добавьте Ritoma" }),
  ).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(page.getByText("EXAMPLEKEY")).toBeFocused();
  await button(page, "К аккаунту").click();
  await expect(pending).toBeVisible();
  await expect(settings).toContainText("Выключена");
  await settings.click();
  await current.fill(password);
  await button(page, "Получить ключ").click();
  await current.fill(password);
  await factor.fill("000000");
  await button(page, "Включить защиту").click();
  await expect(page.getByRole("alert")).toBeVisible();
  await expect(factor).toHaveCount(1);
  await factor.fill("123456");
  await button(page, "Включить защиту").click();
  await expect(page.getByText(first)).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "Сохраните коды" }),
  ).toBeFocused();
  await button(page, "Коды сохранены").click();
  await expect(settings).toContainText("Включена");
  await expect(pending).toHaveCount(0);
  await page.reload();
  await expect(settings).toContainText("Включена");
  await expect(pending).toHaveCount(0);
  await settings.click();
  await button(page, "Обновить резервные коды").click();
  await current.fill(password);
  await factor.fill(first);
  await button(page, "Получить новые коды").click();
  await expect(page.getByText(first)).toHaveCount(0);
  await expect(page.getByText(next)).toBeVisible();
  await button(page, "Коды сохранены").click();
  await settings.click();
  await button(page, "Отключить защиту").click();
  await current.fill(password);
  await factor.fill(next);
  await button(page, "Отключить").click();
  await expect(settings).toContainText("Выключена");
});

test("recover current password from deletion and resume with the emailed link", async ({
  page,
}) => {
  await account(page);
  await page.route("**/v1/auth/password/reset/start", (route) => {
    expect(post(route)).toEqual({ email, locale: "ru" });
    return route.fulfill({
      status: 202,
      json: { challengeId, expiresAt: expiresAt() },
    });
  });
  await page.route("**/v1/auth/password/reset/complete", (route) => {
    expect(post(route)).toEqual({ challengeId, code, newPassword: password });
    return noContent(route);
  });
  await button(page, "Удалить аккаунт").click();
  await button(page, "Забыли пароль?").click();
  await button(page, "Получить код").click();
  await expect(page.getByLabel("Код из письма")).toBeVisible();
  await page.goto(
    origin +
      "/verify-email#action=reset&challengeId=" +
      challengeId +
      "&code=" +
      code,
  );
  await expect(page.getByLabel("Код из письма")).toHaveValue(code);
  await page.getByLabel("Новый пароль").fill(password);
  await button(page, "Сменить пароль").click();
  await expect(page.getByLabel("Электронная почта")).toHaveValue(email);
  await page.reload();
  await expect(button(page, "Войти")).toBeVisible();
});

test("restore deletion after a lost response and isolate another login", async ({
  page,
}) => {
  await account(page);
  let secret = "";
  let requests = 0;
  await page.route("**/v1/auth/account-deletion-requests", (route) => {
    requests++;
    secret = post(route).statusSecret;
    expect(secret).toMatch(/^[a-zA-Z0-9_-]{43}$/);
    expect(route.request().headers()["idempotency-key"]).toHaveLength(36);
    return route.abort("connectionreset");
  });
  await page.route("**/v1/auth/account-deletion-status", (route) => {
    expect(post(route)).toEqual({ statusSecret: secret });
    return route.fulfill({
      json: {
        deletionRequestId: challengeId,
        requestedAt: new Date().toISOString(),
        status: "DELETION_PENDING",
      },
    });
  });
  await button(page, "Удалить аккаунт").click();
  await page.getByLabel("Текущий пароль").fill(password);
  await page.getByRole("checkbox").check();
  await button(page, "Удалить аккаунт").click();
  await expect(page.getByRole("alert")).toBeVisible();
  await button(page, "Проверить, принята ли заявка").click();
  await button(page, "Проверить статус").click();
  await expect(page.getByText(/Заявка принята/)).toBeVisible();
  expect(requests).toBe(1);
  await page.route("**/v1/auth/account", (route) =>
    route.fulfill({ status: 503, json: { code: "UNAVAILABLE" } }),
  );
  await signIn(page);
  await expect(button(page, "Повторить")).toBeVisible();
  await expect(button(page, "Проверить статус удаления")).toHaveCount(0);
});

test("preview a questionnaire and resume the pending account-owned attempt on another login", async ({
  page,
}) => {
  await account(page);
  const pending = {
    onboardingId: challengeId,
    status: "PENDING",
    statusUrl: "/v1/me/goal-attempts/" + challengeId,
  };
  let preview: unknown;
  let accepted = false;
  let finished = false;
  await page.route("**/v1/me/profile", (route) =>
    route.fulfill({
      json: {
        userId: user.id,
        locale: "ru",
        timezone: "Europe/Moscow",
        dietPreferences: [],
        allergies: [],
        sex: null,
        birthDate: null,
        heightCm: null,
        activityLevel: null,
        onboardingCompleted: finished,
        version: finished ? 2 : 1,
      },
    }),
  );
  await page.route("**/v1/me/goal-attempts/current", (route) =>
    accepted && !finished
      ? route.fulfill({ json: pending })
      : route.fulfill({ status: 404, json: { code: "ATTEMPT_NOT_FOUND" } }),
  );
  let expired = false;
  await page.route("**/v1/auth/refresh", (route) =>
    route.fulfill({ status: 401, json: { code: "INVALID_REFRESH_TOKEN" } }),
  );
  await page.route("**/v1/health/nutrition-assessments", (route) => {
    if (!expired) {
      expired = true;
      return route.fulfill({
        status: 401,
        json: { code: "INVALID_ACCESS_TOKEN" },
      });
    }
    preview = post(route);
    expect(preview).toMatchObject({
      purpose: "INITIAL",
      profileVersion: 1,
      birthDate: "1990-04-21",
      heightCm: 170,
      currentWeightKg: 70,
      standardAdultPolicyApplies: false,
    });
    return route.fulfill({
      json: {
        outcome: "NO_CALORIE_GOAL",
        policyVersion: "test",
        assessmentDate: "2026-01-01",
        waterMl: 1500,
        receipt: "test-receipt",
        expiresAt: expiresAt(),
      },
    });
  });
  await page.route("**/v1/me/onboarding", (route) => {
    expect(post(route)).toEqual({ input: preview, receipt: "test-receipt" });
    expect(route.request().headers()["idempotency-key"]).toHaveLength(36);
    accepted = true;
    return route.fulfill({ status: 202, json: pending });
  });
  await page.route("**/v1/me/goal-attempts/" + challengeId, (route) => {
    const status = finished ? "COMPLETED" : "PENDING";
    return route.fulfill({ json: { ...pending, status } });
  });
  await page.route("**/v1/auth/logout", noContent);
  await button(page, "Настройки профиля").click();
  await button(page, "Заполнить анкету питания").click();
  await page.getByLabel("Пол для расчёта").selectOption("MALE");
  await page.getByLabel("Дата рождения").fill("1990-04-21");
  await page.getByLabel("Рост, см").fill("170");
  await page.getByLabel("Вес сейчас, кг").fill("70");
  await page.getByLabel("Физическая активность").selectOption("ACTIVE");
  await page.getByLabel(/Подходит ли вам/).selectOption("no");
  await button(page, "Показать расчёт").click();
  await expect(page.getByText(/чтобы продолжить анкету/)).toBeVisible();
  await page.getByLabel("Электронная почта").fill(email);
  await page.getByLabel("Пароль", { exact: true }).fill(password);
  await button(page, "Войти").click();
  await button(page, "Продолжить анкету").click();
  await expect(page.getByLabel("Вес сейчас, кг")).toHaveValue("70");
  await button(page, "Показать расчёт").click();
  await expect(page.getByText(/без цели по калориям/)).toBeVisible();
  expect(accepted).toBe(false);
  await button(page, "Сохранить анкету и вес").click();
  await expect(page.getByText(/Анкета принята/)).toBeVisible();
  await button(page, "К аккаунту").click();
  await button(page, "Выйти из аккаунта").click();
  await expect(button(page, "Войти")).toBeVisible();
  await signIn(page);
  await button(page, "Настройки профиля").click();
  await expect(page.getByText(/Анкета принята/)).toBeVisible();
  finished = true;
  await page.route("**/v1/me/goals/current", (route) =>
    route.fulfill({ json: { outcome: "NO_CALORIE_GOAL", revision: 1 } }),
  );
  await expect(page.getByText("Профиль заполнен.")).toBeVisible({
    timeout: 15000,
  });
});

test("late activation between preview and acceptance refreshes the profile and preserves the questionnaire", async ({
  page,
}) => {
  await account(page);
  let version = 1;
  const previews: number[] = [];
  const keys: string[] = [];
  const pending = {
    onboardingId: challengeId,
    status: "PENDING",
    statusUrl: "/v1/me/goal-attempts/" + challengeId,
  };
  await page.route("**/v1/me/profile", (route) =>
    route.fulfill({
      json: {
        userId: user.id,
        locale: version === 1 ? "ru" : "en",
        timezone: "Europe/Moscow",
        dietPreferences: [],
        allergies: [],
        sex: null,
        birthDate: null,
        heightCm: null,
        activityLevel: null,
        onboardingCompleted: false,
        version,
      },
    }),
  );
  await page.route("**/v1/me/goal-attempts/current", (route) =>
    route.fulfill({ status: 404, json: { code: "ATTEMPT_NOT_FOUND" } }),
  );
  await page.route("**/v1/health/nutrition-assessments", (route) => {
    const input = post(route);
    previews.push(input.profileVersion);
    expect(input).toMatchObject({
      birthDate: "1990-04-21",
      heightCm: 170,
      currentWeightKg: 70,
      activity: "ACTIVE",
      allergies: ["SOY"],
    });
    return route.fulfill({
      json: {
        outcome: "CALCULATED",
        policyVersion: "test",
        assessmentDate: "2026-01-01",
        waterMl: 1500,
        calories: { kind: "RANGE", low: 2000, high: 2200 },
        receipt: "preview-" + input.profileVersion,
        expiresAt: expiresAt(),
      },
    });
  });
  await page.route("**/v1/me/onboarding", (route) => {
    const { receipt, input } = post(route);
    const key = route.request().headers()["idempotency-key"] ?? "";
    expect(key).toHaveLength(36);
    keys.push(key);
    expect(receipt).toBe("preview-" + input.profileVersion);
    if (input.profileVersion !== version)
      return route.fulfill({
        status: 409,
        json: { code: "NEEDS_NEW_PREVIEW" },
      });
    return route.fulfill({ status: 202, json: pending });
  });
  await page.route("**/v1/me/goal-attempts/" + challengeId, (route) =>
    route.fulfill({ json: pending }),
  );
  await button(page, "Настройки профиля").click();
  await button(page, "Заполнить анкету питания").click();
  await page.getByLabel("Пол для расчёта").selectOption("MALE");
  await page.getByLabel("Дата рождения").fill("1990-04-21");
  await page.getByLabel("Рост, см").fill("170");
  await page.getByLabel("Вес сейчас, кг").fill("70");
  await page.getByLabel("Физическая активность").selectOption("ACTIVE");
  await page.getByText("Аллергены", { exact: true }).click();
  await page.getByLabel("Соя").check();
  await page.getByLabel(/Подходит ли вам/).selectOption("yes");
  await button(page, "Показать расчёт").click();
  await expect(page.getByText(/Энергия 2000/)).toBeVisible();
  version = 2;
  await button(page, "Сохранить анкету и вес").click();
  await expect(page.getByRole("alert")).toContainText(/повторите расчёт/);
  await expect(button(page, "Сохранить анкету и вес")).toBeDisabled();
  await button(page, "Вернуться к анкете").click();
  await expect(page.getByLabel("Вес сейчас, кг")).toHaveValue("70");
  await expect(page.getByLabel("Соя")).toBeChecked();
  await button(page, "Показать расчёт").click();
  await expect(page.getByText(/Энергия 2000/)).toBeVisible();
  expect(previews).toEqual([1, 2]);
  await expect(page.getByLabel("Язык профиля")).toHaveValue("en");
  expect(keys).toHaveLength(1);
  await button(page, "Сохранить анкету и вес").click();
  await expect(page.getByText(/Анкета принята/)).toBeVisible();
  expect(new Set(keys).size).toBe(2);
});

test("changing the login address clears a previous factor challenge", async ({
  page,
}) => {
  const replacement = "another@example.com";
  await page.route("**/v1/auth/email/login", (route) => {
    if (post(route).email === email)
      return route.fulfill({
        status: 401,
        json: { code: "SECOND_FACTOR_REQUIRED" },
      });
    expect(post(route).email).toBe(replacement);
    expect(post(route).secondFactor).toBeUndefined();
    return route.fulfill({
      json: { ...tokens, user: { ...user, email: replacement } },
    });
  });
  await page.route("**/v1/auth/account", (route) =>
    route.fulfill({
      json: { ...user, email: replacement, twoFactorEnabled: false },
    }),
  );
  await signIn(page);
  await expect(page.getByLabel("Код из приложения")).toBeVisible();
  await page.getByLabel("Электронная почта").fill(replacement);
  await expect(page.getByLabel("Код из приложения")).toHaveCount(0);
  await button(page, "Войти").click();
  await expect(page.getByText(replacement)).toBeVisible();
});

test("revoke a different session and change password with explicit reauthentication", async ({
  page,
}) => {
  await account(page);
  let revoked = false;
  const createdAt = new Date().toISOString();
  await page.route("**/v1/auth/sessions", (route) =>
    route.fulfill({
      json: {
        sessions: revoked
          ? []
          : [
              {
                id: challengeId,
                current: false,
                deviceId: "Телефон",
                createdAt,
                expiresAt: expiresAt(),
                lastActivityAt: createdAt,
              },
            ],
      },
    }),
  );
  await page.route("**/v1/auth/sessions/revoke", (route) => {
    expect(post(route)).toEqual({
      sessionId: challengeId,
      currentPassword: password,
    });
    revoked = true;
    return noContent(route);
  });
  await page.route("**/v1/auth/password/change", (route) => {
    expect(post(route)).toEqual({
      currentPassword: password,
      newPassword: password + "!",
    });
    return noContent(route);
  });
  await button(page, "Устройства").click();
  await button(page, "Завершить сеанс").click();
  await page.getByLabel("Текущий пароль").fill(password);
  await button(page, "Завершить сеанс").click();
  await expect(page.getByText("Сеанс завершён.")).toBeVisible();
  expect(revoked).toBe(true);
  await button(page, "К аккаунту").click();
  await button(page, "Сменить пароль").click();
  await page.getByLabel("Текущий пароль").fill(password);
  await page.getByLabel("Новый пароль").fill(password + "!");
  await button(page, "Сохранить пароль").click();
  await expect(button(page, "Войти")).toBeVisible();
});

async function requestChange(page: Page, address: string) {
  await button(page, "Сменить почту").click();
  await page.getByLabel("Новая почта").fill(address);
  await page.getByLabel("Текущий пароль").fill(password);
  await button(page, "Получить код").click();
}

test("a delayed email change cannot replace the newer OTP form or its saved request", async ({
  page,
}) => {
  const first = "first@example.com";
  const second = "second@example.com";
  const start = "**/v1/auth/email/change/start";
  let release!: () => void;
  const delayed = new Promise<void>((resolve) => {
    release = resolve;
  });
  await account(page);
  await page.route("**/v1/auth/config", (route) =>
    route.fulfill({ json: { russianDomainsOnly: false } }),
  );
  await page.route(start, async (route) => {
    const stale = post(route).email === first;
    if (stale) await delayed;
    await route.fulfill({
      status: 202,
      json: {
        challengeId: stale
          ? "12bcb4c9-da97-4bf8-acd9-d65cfda4a083"
          : challengeId,
        expiresAt: expiresAt(),
      },
    });
  });
  await page.route("**/v1/auth/email/change/complete", (route) => {
    expect(post(route)).toEqual({ challengeId, code });
    return noContent(route);
  });
  await Promise.all([page.waitForRequest(start), requestChange(page, first)]);
  await button(page, "Назад").click();
  await requestChange(page, second);
  await expect(page.getByText(second)).toBeVisible();
  const response = page.waitForResponse(start);
  release();
  await (await response).finished();
  await button(page, "К аккаунту").click();
  await button(page, "Подтвердить новую почту").click();
  await expect(page.getByText(second)).toBeVisible();
  await page.reload();
  await button(page, "Подтвердить новую почту").click();
  await expect(page.getByText(second)).toBeVisible();
  await page.getByLabel("Код из письма").fill(code);
  await button(page, "Подтвердить почту").click();
  await expect(page.getByLabel("Электронная почта")).toHaveValue(second);
});

for (const newer of ["2FA", "email change", "pending 2FA"]) {
  const duringActivation = newer === "pending 2FA";
  test(
    duringActivation
      ? "email change waits for pending 2FA confirmation in another tab"
      : "a delayed change in another tab cannot outlive " + newer,
    async ({ page, context }) => {
      const first = "first@example.com";
      const second = "second@example.com";
      const other = await context.newPage();
      let enabled = false;
      let earlyChange = false;
      let release!: () => void;
      const delayed = new Promise<void>((resolve) => {
        release = resolve;
      });
      await context.route("**/v1/auth/**", async (route) => {
        switch (path(route)) {
          case "email/login":
            return route.fulfill({ json: { ...tokens, user } });
          case "account":
            return route.fulfill({
              json: { ...user, twoFactorEnabled: enabled },
            });
          case "config":
            return route.fulfill({ json: { russianDomainsOnly: false } });
          case "two-factor/setup":
            return route.fulfill({
              json: {
                secret: "EXAMPLEKEY",
                expiresAt: expiresAt(),
                provisioningUri: "otpauth://totp/example",
              },
            });
          case "two-factor/confirm":
            if (duringActivation) await delayed;
            enabled = true;
            return route.fulfill({
              json: { recoveryCodes: ["ab".repeat(16)] },
            });
          case "email/change/start": {
            const stale = post(route).email === first;
            if (duringActivation && !enabled) earlyChange = true;
            if (enabled && !post(route).secondFactor)
              return route.fulfill({
                status: 401,
                json: { code: "SECOND_FACTOR_REQUIRED" },
              });
            if (stale) await delayed;
            return route.fulfill({
              status: 202,
              json: {
                challengeId: stale
                  ? "12bcb4c9-da97-4bf8-acd9-d65cfda4a083"
                  : challengeId,
                expiresAt: expiresAt(),
              },
            });
          }
          default:
            throw new Error("Unexpected request");
        }
      });
      await signIn(page);
      await expect(page.getByText(email)).toBeVisible();
      await other.goto(origin);
      await expect(other.getByText(email)).toBeVisible();
      if (!duringActivation)
        await Promise.all([
          page.waitForRequest("**/v1/auth/email/change/start"),
          requestChange(page, first),
        ]);
      if (newer !== "email change") {
        await other
          .getByRole("button", { name: /Двухфакторная защита/ })
          .click();
        await other.getByLabel("Текущий пароль").fill(password);
        await button(other, "Получить ключ").click();
        await other.getByLabel("Код из приложения").fill("123456");
        await other.getByLabel("Текущий пароль").fill(password);
        await Promise.all([
          other.waitForRequest("**/v1/auth/two-factor/confirm"),
          button(other, "Включить защиту").click(),
        ]);
        if (duringActivation) {
          await requestChange(page, second);
          await expect
            .poll(
              async () =>
                earlyChange ||
                page.evaluate(async () =>
                  (await navigator.locks.query()).pending?.some(
                    (lock) => lock.name === "ritoma-email-change",
                  ),
                ),
            )
            .toBe(true);
          expect(earlyChange).toBe(false);
          release();
          await button(other, "Коды сохранены").click();
          await page.getByLabel("Код из приложения").fill("012345");
          await button(page, "Получить код").click();
          await expect(page.getByText(second)).toBeVisible();
          await page.reload();
          await button(page, "Подтвердить новую почту").click();
          await expect(page.getByText(second)).toBeVisible();
          return;
        }
        await button(other, "Коды сохранены").click();
      } else {
        await requestChange(other, second);
        await expect(other.getByText(second)).toBeVisible();
      }
      release();
      await expect(
        page.getByRole("status").filter({ hasText: "Запрос кода устарел" }),
      ).toBeVisible();
      await expect(page.getByText(email)).toBeVisible();
      await expect(page.getByLabel("Код из письма")).toHaveCount(0);
      await page.reload();
      await expect(page.getByText(email)).toBeVisible();
      const pending = button(page, "Подтвердить новую почту");
      if (newer === "2FA") {
        await expect(pending).toHaveCount(0);
      } else {
        await pending.click();
        await expect(page.getByText(second)).toBeVisible();
      }
    },
  );
}

test("verify an internationalised replacement address before sign-out", async ({
  page,
}) => {
  const replacement = "reader@пример.рф";
  await account(page);
  await page.route("**/v1/auth/config", (route) =>
    route.fulfill({ json: { russianDomainsOnly: true } }),
  );
  await page.route("**/v1/auth/email/change/start", (route) => {
    expect(post(route)).toEqual({
      email: replacement,
      currentPassword: password,
      locale: "ru",
    });
    return route.fulfill({
      status: 202,
      json: { challengeId, expiresAt: expiresAt() },
    });
  });
  await page.route("**/v1/auth/email/change/complete", (route) => {
    expect(route.request().headers().authorization).toEqual(
      "Bearer " + tokens.accessToken,
    );
    expect(post(route)).toEqual({ challengeId, code });
    return noContent(route);
  });
  await button(page, "Сменить почту").click();
  await expect(page.getByText(/Если адрес доступен/)).toBeVisible();
  await page.getByLabel("Новая почта").fill(replacement);
  await page.getByLabel("Текущий пароль").fill(password);
  await button(page, "Получить код").click();
  await expect(page.getByText(/Если адрес доступен/)).toBeVisible();
  await expect(page.getByText(/Введите одноразовый код/)).toBeVisible();
  await page.goto(
    origin +
      "/verify#action=change&challengeId=" +
      challengeId +
      "&code=" +
      code,
  );
  await expect(button(page, "Подтвердить новую почту")).toBeVisible();
  expect(new URL(page.url()).hash).toBe("");
  await button(page, "Подтвердить новую почту").click();
  const otp = page.getByLabel("Код из письма");
  await expect(otp).toHaveValue("");
  await expect(otp).toHaveAttribute("autocomplete", "one-time-code");
  for (const invalid of ["", "12345", "12345a", "12345678"]) {
    await otp.fill(invalid);
    await button(page, "Подтвердить почту").click();
    await expect(otp).toBeFocused();
  }
  await otp.fill(code);
  await otp.press("Enter");
  await expect(page.getByLabel("Электронная почта")).toHaveValue(replacement);
});

for (const statusAvailable of [true, false]) {
  test(
    "accepted deletion status availability " + statusAvailable,
    async ({ page }) => {
      await account(page);
      await page.route("**/v1/auth/account-deletion-requests", (route) =>
        route.fulfill({
          status: 202,
          json: {
            statusAvailable,
            deletionRequestId: challengeId,
            requestedAt: new Date().toISOString(),
            status: "DELETION_PENDING",
          },
        }),
      );
      await button(page, "Удалить аккаунт").click();
      await page.getByLabel("Текущий пароль").fill(password);
      await page.getByRole("checkbox").check();
      await button(page, "Удалить аккаунт").click();
      if (statusAvailable) {
        await expect(page.getByText(/Заявка принята/)).toBeVisible();
        await page.route("**/v1/auth/account-deletion-status", (route) =>
          route.fulfill({ status: 404 }),
        );
        await button(page, "Проверить статус").click();
        await page.getByRole("checkbox").check();
        await button(page, "Убрать статус из браузера").click();
      } else {
        await expect(page.getByText(/первую заявку/)).toBeVisible();
      }
      await expect(button(page, "Войти")).toBeVisible();
      await page.reload();
      await expect(button(page, "Войти")).toBeVisible();
      await expect(button(page, "Проверить статус удаления")).toHaveCount(0);
    },
  );
}

const deletionAccepted = () => ({
  deletionRequestId: challengeId,
  status: "DELETION_PENDING",
  requestedAt: new Date().toISOString(),
  statusAvailable: true,
});

async function submitDeletion(page: Page) {
  await button(page, "Удалить аккаунт").click();
  await page.getByLabel("Текущий пароль").fill(password);
  await page.getByRole("checkbox").check();
  await button(page, "Удалить аккаунт").click();
}

test("a second account's 503 preserves the first deletion receipt after logout", async ({
  page,
}) => {
  await account(page);
  const secrets: string[] = [];
  const lookups: string[] = [];
  await page.route("**/v1/auth/account-deletion-requests", (route) => {
    secrets.push(post(route).statusSecret);
    return secrets.length === 1
      ? route.fulfill({ status: 202, json: deletionAccepted() })
      : route.fulfill({ status: 503, json: { code: "UNAVAILABLE" } });
  });
  await page.route("**/v1/auth/account-deletion-status", (route) => {
    const secret = post(route).statusSecret;
    lookups.push(secret);
    return secret === secrets[0]
      ? route.fulfill({ json: deletionAccepted() })
      : route.fulfill({ status: 404, json: { code: "NOT_FOUND" } });
  });
  await page.route("**/v1/auth/logout", noContent);
  await submitDeletion(page);
  await expect(page.getByText(/Заявка принята/)).toBeVisible();
  const second = {
    id: "12bcb4c9-da97-4bf8-acd9-d65cfda4a083",
    email: "other@example.com",
  };
  await page.route("**/v1/auth/account", (route) =>
    route.fulfill({ json: { ...second, twoFactorEnabled: false } }),
  );
  await page.route("**/v1/auth/email/login", (route) =>
    route.fulfill({
      json: { ...tokens, accessToken: "second-access", user: second },
    }),
  );
  await button(page, "Назад").click();
  await page.getByLabel("Электронная почта").fill(second.email);
  await page.getByLabel("Пароль", { exact: true }).fill(password);
  await button(page, "Войти").click();
  await expect(page.getByText(second.email)).toBeVisible();
  await expect(button(page, "Проверить статус удаления")).toHaveCount(0);
  await submitDeletion(page);
  await expect(page.getByRole("alert")).toBeVisible();
  expect(secrets[1]).not.toBe(secrets[0]);
  await button(page, "Проверить, принята ли заявка").click();
  await button(page, "Проверить статус").click();
  await expect(page.getByRole("alert")).toBeVisible();
  expect(lookups).toEqual([secrets[1]]);
  await button(page, "Назад").click();
  await button(page, "Выйти из аккаунта").click();
  await expect(button(page, "Войти")).toBeVisible();
  await page.reload();
  await button(page, "Проверить статус удаления").click();
  await button(page, "Проверить статус").click();
  await expect.poll(() => lookups.length).toBe(2);
  expect(lookups[1]).toBe(secrets[0]);
  await expect(page.getByText(/Заявка принята/)).toBeVisible();
  const selector = page.getByLabel("Сохранённая заявка");
  await expect(selector).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth,
    ),
  ).toBe(true);
  if ((page.viewportSize()?.width ?? 0) > 1280) {
    await page.setViewportSize({ width: 1280, height: 720 });
    await expect(selector).toBeVisible();
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= window.innerWidth,
      ),
    ).toBe(true);
  }
  const { violations } = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  expect(violations).toEqual([]);
  await selector.selectOption({ label: "Заявка №2" });
  await expect(page.getByText(/Заявка принята/)).toHaveCount(0);
  await button(page, "Проверить статус").press("Enter");
  await expect(page.getByRole("alert")).toBeVisible();
  expect(lookups[2]).toBe(secrets[1]);
  await page.getByRole("checkbox").check();
  await button(page, "Убрать статус из браузера").click();
  await button(page, "Проверить статус удаления").click();
  await expect(selector).toHaveCount(0);
  await button(page, "Проверить статус").click();
  await expect(page.getByText(/Заявка принята/)).toBeVisible();
  expect(lookups[3]).toBe(secrets[0]);
});

test("a deletion retry after 429 and reload keeps the key and status secret", async ({
  page,
}) => {
  await account(page);
  const attempts: { key: string | undefined; secret: string }[] = [];
  await page.route("**/v1/auth/account-deletion-requests", (route) => {
    attempts.push({
      key: route.request().headers()["idempotency-key"],
      secret: post(route).statusSecret,
    });
    return attempts.length === 1
      ? route.fulfill({
          status: 429,
          headers: { "Retry-After": "1" },
          json: { code: "WAIT" },
        })
      : route.fulfill({ status: 202, json: deletionAccepted() });
  });
  await submitDeletion(page);
  await expect(page.getByRole("alert")).toBeVisible();
  await expect(button(page, "Удалить аккаунт")).toBeEnabled();
  await page.reload();
  await submitDeletion(page);
  await expect(page.getByText(/Заявка принята/)).toBeVisible();
  expect(attempts[0]?.key).toHaveLength(36);
  expect(attempts[0]?.secret).toHaveLength(43);
  expect(attempts[1]).toEqual(attempts[0]);
});

test("an earlier email change remains usable after another tab gets 401", async ({
  page,
  context,
}) => {
  const first = "first@example.com";
  const start = "**/v1/auth/email/change/start";
  let release!: () => void;
  const delayed = new Promise<void>((resolve) => {
    release = resolve;
  });
  await account(page);
  await context.route("**/v1/auth/account", (route) =>
    route.fulfill({ json: { ...user, twoFactorEnabled: false } }),
  );
  await context.route("**/v1/auth/config", (route) =>
    route.fulfill({ json: { russianDomainsOnly: false } }),
  );
  await context.route(start, async (route) => {
    if (post(route).email !== first)
      return route.fulfill({
        status: 401,
        json: { code: "INVALID_CREDENTIALS" },
      });
    await delayed;
    return route.fulfill({
      status: 202,
      json: { challengeId, expiresAt: expiresAt() },
    });
  });
  await page.route("**/v1/auth/email/change/complete", (route) => {
    expect(post(route)).toEqual({ challengeId, code });
    return noContent(route);
  });
  const other = await context.newPage();
  await other.goto(origin);
  await expect(other.getByText(email)).toBeVisible();
  await Promise.all([page.waitForRequest(start), requestChange(page, first)]);
  await requestChange(other, "second@example.com");
  await expect(other.getByRole("alert")).toBeVisible();
  release();
  await expect(page.getByLabel("Код из письма")).toBeVisible();
  await page.reload();
  await button(page, "Подтвердить новую почту").click();
  await expect(page.getByText(first)).toBeVisible();
  await page.getByLabel("Код из письма").fill(code);
  await button(page, "Подтвердить почту").click();
  await expect(page.getByLabel("Электронная почта")).toHaveValue(first);
});

test("explicitly saving the default locale sends a versioned PATCH", async ({
  page,
}) => {
  await account(page);
  const patches: unknown[] = [];
  await page.route("**/v1/me/goal-attempts/current", (route) =>
    route.fulfill({ status: 404, json: { code: "ATTEMPT_NOT_FOUND" } }),
  );
  await page.route("**/v1/me/profile", (route) => {
    if (route.request().method() === "PATCH") {
      patches.push(post(route));
      expect(route.request().headers()["idempotency-key"]).toHaveLength(36);
    }
    return route.fulfill({
      json: {
        userId: user.id,
        locale: "ru",
        timezone: "Europe/Moscow",
        dietPreferences: [],
        allergies: [],
        sex: null,
        birthDate: null,
        heightCm: null,
        activityLevel: null,
        onboardingCompleted: false,
        version: 1 + patches.length,
      },
    });
  });
  await button(page, "Настройки профиля").click();
  await expect(page.getByLabel("Язык профиля")).toHaveValue("ru");
  await button(page, "Сохранить настройки").click();
  await expect(page.getByText("Настройки сохранены.")).toBeVisible();
  expect(patches).toEqual([{ locale: "ru", version: 1 }]);
});
