import assert from "node:assert/strict";
import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { browserHarness } from "./harness.mjs";

// Run only against the disposable localhost stack. No upstream tokens or
// production mailboxes are needed. Do not log mail bodies, codes or passwords.
const mailbox = "http://127.0.0.1:8025";
const freshAddress = () => "web-" + randomUUID() + "@example.ru";
const freshPassword = () => randomBytes(24).toString("base64url");

async function mail(path) {
  const response = await fetch(mailbox + "/api/v1/" + path, {
    redirect: "error",
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, 200, "Mailpit API unavailable");
  return response.json();
}

async function verification(email, action, challengeId) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    const { messages } = await mail("messages?limit=100");
    for (const summary of messages) {
      if (!summary.To.some((entry) => entry.Address === email)) continue;
      const { Text } = await mail("message/" + encodeURIComponent(summary.ID));
      if (action === "change") {
        const code = /(?:one-time code|одноразовый код) ([0-9]{6})\b/u.exec(
          Text,
        )?.[1];
        if (code) {
          assert.ok(!Text.includes("#action="));
          return code;
        }
      } else {
        const fragment = /#(action=\w+&challengeId=[\w-]+&code=\d{6})\b/.exec(
          Text,
        )?.[1];
        if (!fragment) continue;
        const data = new URLSearchParams(fragment);
        if (
          data.get("action") === action &&
          data.get("challengeId") === challengeId
        )
          return data.get("code");
      }
    }
    await sleep(350);
  }
  throw new Error("Missing matching " + action + " email from Notification");
}

// Local test authenticator for the seed issued by the disposable stack.
// All operations use the current 30-second step, including initial enrollment.
function otp(uri) {
  const secret = new URL(uri).searchParams.get("secret");
  assert.ok(
    secret && /^[A-Z2-7]{32}$/.test(secret),
    "Invalid provisioning URI",
  );
  const bits = Array.from(secret, (letter) =>
    "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
      .indexOf(letter)
      .toString(2)
      .padStart(5, "0"),
  ).join("");
  const key = Buffer.from(
    bits.match(/.{8}/g).map((octet) => Number.parseInt(octet, 2)),
  );
  const counter = Buffer.alloc(8);
  const step = Math.floor(Date.now() / 30000);
  counter.writeBigUInt64BE(BigInt(step));
  const digest = createHmac("sha1", key).update(counter).digest();
  const number = digest.readUInt32BE(digest.at(-1) & 15) & 0x7fffffff;
  return { step, code: String(number % 1000000).padStart(6, "0") };
}

// Keep test diagnostics limited to operation, HTTP status and normalized code.
async function invoke(page, action, body) {
  return page.evaluate(
    async ({ action, body }) => {
      try {
        const current = await globalThis.client.read();
        const value =
          action === "read"
            ? current.authenticated
            : await globalThis.client[action](current, body);
        return { ok: true, value };
      } catch (error) {
        return {
          ok: false,
          status: error.status ?? error.response?.status,
          code: error.code ?? error.name,
        };
      }
    },
    { action, body },
  );
}

async function submit(page, action, body) {
  const result = await invoke(page, action, body);
  if (!result.ok)
    throw new Error(action + " failed: " + result.status + " " + result.code);
  return result.value;
}

async function denied(page, action, body, status, code) {
  const result = await invoke(page, action, body);
  assert.equal(result.ok, false, action + " should be denied");
  assert.equal(result.status, status, action);
  if (code) assert.equal(result.code, code, action);
}

async function signUp(first, other, email, password) {
  const { challengeId } = await submit(first, "startSignup", {
    email,
    locale: "ru",
  });
  const code = await verification(email, "signup", challengeId);
  await submit(other, "completeSignup", {
    challengeId,
    code,
    newPassword: password,
  });
  assert.equal(await submit(first, "read"), false);
  assert.equal(await submit(other, "read"), false);
}

async function activateOwner(admin, otherAdmin, secret, login) {
  const password = freshPassword();
  const tabs = [admin, otherAdmin];
  const starts = await Promise.all(
    tabs.map((tab) => invoke(tab, "startActivation", { secret, password })),
  );
  assert.equal(
    starts.filter((start) => start.ok).length,
    1,
    "Only one activation may win",
  );
  const winner = starts.findIndex((start) => start.ok);
  assert.ok([401, 409].includes(starts[1 - winner].status));
  const { totpUri } = starts[winner].value;
  const { code, step } = otp(totpUri);
  await submit(tabs[winner], "confirmActivation", { code });
  for (const page of tabs) assert.equal(await submit(page, "read"), false);
  await denied(admin, "login", { login, password, secondFactor: code }, 401);
  await sleep(Math.max(0, (step + 1) * 30000 + 50 - Date.now()));
  const signedIn = await submit(admin, "login", {
    login,
    password,
    secondFactor: otp(totpUri).code,
  });
  assert.equal(signedIn.authenticated, true);
  assert.equal(await submit(otherAdmin, "read"), false);
}

async function checkTraffic(context) {
  const problems = [];
  // Inspect bytes before the generated client drops unknown response fields.
  // Explicitly consume even bodies the caller only checks for HTTP status.
  await context.addInitScript(() => {
    const fetch = globalThis.fetch.bind(globalThis);
    globalThis.fetch = async (...args) => {
      const response = await fetch(...args);
      if (
        response.status !== 204 &&
        response.headers.get("content-type")?.includes("application/json")
      ) {
        const body = await response.clone().text();
        if (
          /"(?:accessToken|refreshToken|sessionToken|activationId|statusSecret|idempotencyKey)"\s*:/i.test(
            body,
          )
        )
          throw new Error("Private credential crossed browser API");
      }
      return response;
    };
  });
  context.on("response", (response) => {
    if (!response.url().includes("/api/")) return;
    if (!response.headers()["cache-control"]?.includes("no-store"))
      problems.push("cacheable response");
  });
  context.on("request", (request) => {
    if (!request.url().includes("/api/")) return;
    if (
      request.url().includes("?") ||
      request.headers().authorization ||
      request.headers()["idempotency-key"]
    )
      problems.push("unexpected credentials channel");
  });
  return async () => {
    assert.deepEqual(problems, []);
    const cookies = await context.cookies();
    assert.ok(cookies.length);
    for (const cookie of cookies) {
      assert.ok(
        cookie.name.startsWith("__Host-") &&
          cookie.httpOnly &&
          cookie.secure &&
          cookie.path === "/" &&
          cookie.sameSite === "Strict",
      );
    }
    for (const page of context.pages()) {
      const clean = await page.evaluate(
        async () =>
          globalThis.document.cookie === "" &&
          localStorage.length === 0 &&
          sessionStorage.length === 0 &&
          (await globalThis.indexedDB.databases()).length === 0,
      );
      assert.ok(clean, "unexpected browser storage");
    }
  };
}

test(
  "live site and owner flows through isolated BFF origins",
  { timeout: 360000 },
  async (t) => {
    const harness = await browserHarness(t);
    const primary = await harness.context();
    const independent = await harness.context();
    const verifyPrimary = await checkTraffic(primary);
    const verifyIndependent = await checkTraffic(independent);
    const site = await harness.tab(primary, "site");
    const second = await harness.tab(primary, "site");
    const other = await harness.tab(independent, "site");
    const admin = await harness.tab(primary, "admin");
    const otherAdmin = await harness.tab(independent, "admin");

    const email = freshAddress();
    const nextEmail = freshAddress();
    const password = freshPassword();
    const resetPassword = freshPassword();
    const updatedPassword = freshPassword();
    const siteOnly = process.argv.includes("--site-only");
    if (!siteOnly)
      assert.ok(
        process.env.COOKIE_TEST_OWNER_SECRET &&
          process.env.COOKIE_TEST_OWNER_LOGIN,
        "Missing disposable owner fixture",
      );

    // Protected endpoints in the other realm never reach an application handler.
    for (const [tab, path, method] of [
      [admin, "/api/account", "GET"],
      [site, "/api/activation/start", "POST"],
    ]) {
      const status = await tab.evaluate(
        async ({ path, method }) => (await fetch(path, { method })).status,
        { path, method },
      );
      assert.equal(status, 404);
    }

    const controls =
      process.env.COOKIE_TEST_DISPOSABLE_STACK === "1"
        ? await import("../../../backend/services/web_bff/ops/live-control.mjs")
        : null;
    const policy = await submit(site, "config");
    assert.equal(typeof policy.russianDomainsOnly, "boolean");
    await signUp(site, other, email, password);
    assert.equal(
      (await submit(site, "login", { email, password })).authenticated,
      true,
    );
    const initialAccount = await submit(second, "account");
    assert.equal(initialAccount.email, email);
    if (controls) {
      controls.expireAccess(initialAccount.id);
      assert.equal(await submit(second, "read"), true);
      assert.equal((await submit(site, "account")).id, initialAccount.id);
      t.diagnostic("Access token rotated through real Identity");
    }
    const locale = await submit(site, "locale");
    assert.deepEqual(Object.keys(locale).sort(), ["locale", "version"]);
    assert.equal(locale.locale, "ru");
    const explicit = await submit(second, "updateLocale", locale);
    assert.ok(explicit.version > locale.version);
    await denied(site, "updateLocale", locale, 409);
    const changed = await submit(site, "updateLocale", {
      ...explicit,
      locale: "en",
    });
    assert.equal(changed.locale, "en");
    assert.deepEqual(await submit(second, "locale"), changed);
    t.diagnostic("Signup, login, explicit locale and stale version checked");

    await submit(other, "login", { email, password });
    const { sessions } = await submit(site, "sessions");
    const remote = sessions.find((session) => !session.current);
    assert.ok(remote);
    await submit(site, "revokeSessions", {
      sessionId: remote.id,
      currentPassword: password,
    });
    assert.equal(await submit(other, "read"), false);
    assert.equal(await submit(site, "read"), true);

    const reset = await submit(other, "startPasswordReset", {
      email,
      locale: "en",
    });
    const code = await verification(email, "reset", reset.challengeId);
    await submit(other, "completePasswordReset", {
      challengeId: reset.challengeId,
      code,
      newPassword: resetPassword,
    });
    assert.equal(await submit(other, "read"), false);
    assert.equal(await submit(site, "read"), false);
    await submit(site, "login", { email, password: resetPassword });

    // The coordinator intentionally serializes the two starts. The failure
    // must not replace the first receipt kept on the server.
    const [challenge] = await Promise.all([
      submit(site, "startEmailChange", {
        email: nextEmail,
        currentPassword: resetPassword,
        locale: "ru",
      }),
      denied(
        second,
        "startEmailChange",
        { email: freshAddress(), currentPassword: freshPassword() },
        401,
      ),
    ]);
    const reopened = await harness.tab(primary, "site");
    const pending = await submit(reopened, "pendingEmailChanges");
    assert.ok(
      pending.challenges.some(
        (item) => item.challengeId === challenge.challengeId,
      ),
    );
    const mailCode = await verification(
      nextEmail,
      "change",
      challenge.challengeId,
    );
    await submit(reopened, "completeEmailChange", {
      challengeId: challenge.challengeId,
      code: mailCode,
    });
    assert.equal(await submit(site, "read"), false);
    await submit(site, "login", { email: nextEmail, password: resetPassword });
    await submit(site, "changePassword", {
      currentPassword: resetPassword,
      newPassword: updatedPassword,
    });
    assert.equal(await submit(site, "read"), false);
    t.diagnostic(
      "Session revocation, password reset and credential changes checked",
    );

    const credentials = { email: nextEmail, password: updatedPassword };
    const currentPassword = updatedPassword;
    await submit(site, "login", credentials);
    await submit(other, "login", credentials);
    const setup = await submit(site, "setupTwoFactor", { currentPassword });
    const { recoveryCodes } = await submit(site, "confirmTwoFactor", {
      currentPassword,
      secondFactor: otp(setup.provisioningUri).code,
    });
    assert.equal(recoveryCodes.length, 10);
    assert.equal(await submit(other, "read"), false);
    assert.equal((await submit(site, "account")).twoFactorEnabled, true);
    await submit(site, "logout");
    await denied(site, "login", credentials, 401, "SECOND_FACTOR_REQUIRED");
    await submit(site, "login", {
      ...credentials,
      secondFactor: recoveryCodes[0],
    });
    const rotated = await submit(site, "rotateRecoveryCodes", {
      currentPassword,
      secondFactor: recoveryCodes[1],
    });
    assert.equal(rotated.recoveryCodes.length, 10);
    await submit(site, "disableTwoFactor", {
      currentPassword,
      secondFactor: rotated.recoveryCodes[0],
    });
    assert.equal((await submit(site, "account")).twoFactorEnabled, false);
    t.diagnostic("Site TOTP, recovery codes and factor removal checked");

    if (!siteOnly) {
      await activateOwner(
        admin,
        otherAdmin,
        process.env.COOKIE_TEST_OWNER_SECRET,
        process.env.COOKIE_TEST_OWNER_LOGIN,
      );
      assert.equal(await submit(site, "read"), true);
      if (process.env.COOKIE_TEST_OWNER2_SECRET) {
        const another = await harness.context();
        const last = await harness.tab(another, "admin");
        await activateOwner(
          otherAdmin,
          last,
          process.env.COOKIE_TEST_OWNER2_SECRET,
          process.env.COOKIE_TEST_OWNER2_LOGIN,
        );
        if (controls) {
          controls.disableSecondOwner();
          assert.equal(await submit(otherAdmin, "read"), false);
        } else {
          await submit(otherAdmin, "logout");
        }
        assert.equal(await submit(admin, "read"), true);
      }
      await submit(site, "logout");
      assert.equal(await submit(admin, "read"), true);
      await submit(site, "login", credentials);
      await submit(admin, "logout");
      assert.equal(await submit(site, "read"), true);
      t.diagnostic("Owner activation and session isolation checked");
    }

    const accepted = await submit(site, "requestDeletion", { currentPassword });
    assert.equal(accepted.statusAvailable, true);
    if (controls) {
      await controls.assertErasure(
        initialAccount.id,
        accepted.deletionRequestId,
      );
      t.diagnostic("JetStream cleanup confirmed in the site database");
    }
    assert.equal(await submit(second, "read"), false);
    const status = await submit(second, "deletionStatus");
    assert.ok(
      status.receipts.some(
        (item) => item.deletionRequestId === accepted.deletionRequestId,
      ),
    );
    await denied(other, "deletionStatus", undefined, 403);
    const anotherEmail = freshAddress();
    const anotherPassword = freshPassword();
    await signUp(site, other, anotherEmail, anotherPassword);
    await submit(site, "login", {
      email: anotherEmail,
      password: anotherPassword,
    });
    const blocked = await second.evaluate(async () => {
      const session = await globalThis.client.read();
      const response = await fetch("/api/deletion/status", {
        method: "POST",
        headers: { "X-CSRF-Token": session.csrfToken },
      });
      return response.status;
    });
    assert.equal(blocked, 403);
    await submit(site, "logout");
    const previous = await submit(second, "deletionStatus");
    assert.ok(
      previous.receipts.some(
        (item) => item.deletionRequestId === accepted.deletionRequestId,
      ),
    );
    t.diagnostic("Deletion receipt across account switch checked");
    await verifyPrimary();
    await verifyIndependent();
  },
);
