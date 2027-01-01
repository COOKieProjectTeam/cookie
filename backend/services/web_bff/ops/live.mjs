// Disposable Compose project only. Never print the temporary credentials.
import { execFileSync } from "node:child_process";
import { generateKeyPairSync, randomBytes } from "node:crypto";
import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { setTimeout as sleep } from "node:timers/promises";
import { get } from "node:https";

const folder = ".cache/web-bff/owner-test";
import { provisionOwner } from "./live-control.mjs";

function prepare() {
  if (existsSync(folder)) return;
  mkdirSync(folder, { mode: 0o700 });
  const { privateKey, publicKey } = generateKeyPairSync("ec", {
    namedCurve: "P-256",
  });
  const exportKey = (key) => ({
    ...key.export({ format: "jwk" }),
    kid: "owner-test",
  });
  // The host directory is private. The two individual mounts must be readable by UID 10001.
  writeFileSync(
    folder + "/private.json",
    JSON.stringify(exportKey(privateKey)),
    { mode: 0o444 },
  );
  writeFileSync(
    folder + "/public.json",
    JSON.stringify({ keys: [exportKey(publicKey)] }),
    { mode: 0o444 },
  );
  writeFileSync(
    folder + "/factor.env",
    "COOKIE_IDENTITY_OWNER_FACTOR_KEY=" +
      randomBytes(32).toString("base64url") +
      "\n",
    { mode: 0o600 },
  );
}

async function ready(host) {
  for (let i = 0; i < 80; i++) {
    const ok = await new Promise((resolve) => {
      const request = get(
        {
          hostname: "127.0.0.1",
          port: 8443,
          servername: host,
          path: "/api/session",
          headers: { Host: host + ":8443" },
          rejectUnauthorized: false,
        },
        (response) => {
          response.resume();
          resolve(response.statusCode === 200);
        },
      );
      request.on("error", () => resolve(false));
      request.setTimeout(2000, () => request.destroy());
    });
    if (ok) return;
    await sleep(1000);
  }
  throw new Error("BFF did not become ready on " + host);
}

if (process.argv.includes("--prepare")) {
  prepare();
} else {
  await Promise.all(["site.localhost", "admin.localhost"].map(ready));
  const first = provisionOwner(1);
  const second = provisionOwner(2);
  const env = {
    ...process.env,
    COOKIE_TEST_DISPOSABLE_STACK: "1",
    COOKIE_TEST_OWNER_LOGIN: first.login,
    COOKIE_TEST_OWNER_SECRET: first.secret,
    COOKIE_TEST_OWNER2_LOGIN: second.login,
    COOKIE_TEST_OWNER2_SECRET: second.secret,
  };
  execFileSync(process.execPath, ["tools/frontend/browser/live.mjs"], {
    env,
    stdio: "inherit",
  });
}
