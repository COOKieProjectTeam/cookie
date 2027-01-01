import assert from "node:assert/strict";
import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";

// Run only against the disposable localhost stack. No upstream tokens or
// production mailboxes are needed. Do not log mail bodies, codes or passwords.
const mailbox = "http://127.0.0.1:8025";
export const freshAddress = () => "web-" + randomUUID() + "@example.ru";
export const freshPassword = () => randomBytes(24).toString("base64url");

async function mail(path) {
  const response = await fetch(mailbox + "/api/v1/" + path, {
    redirect: "error",
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, 200, "Mailpit API unavailable");
  return response.json();
}

export async function verification(email, action, challengeId, link = false) {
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
        ) {
          if (!link) return data.get("code");
          const href = "https://site.localhost:8443/verify-email#" + fragment;
          assert.ok(Text.includes(href), "Unexpected verification URL");
          return href;
        }
      }
    }
    await sleep(350);
  }
  throw new Error("Missing matching " + action + " email from Notification");
}

// Local test authenticator for the seed issued by the disposable stack.
// All operations use the current 30-second step, including initial enrollment.
export function otp(uri) {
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
export async function invoke(page, action, body) {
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

export async function submit(page, action, body) {
  const result = await invoke(page, action, body);
  if (!result.ok)
    throw new Error(action + " failed: " + result.status + " " + result.code);
  return result.value;
}
