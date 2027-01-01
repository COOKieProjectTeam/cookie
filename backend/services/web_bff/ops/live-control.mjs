// Operator checks restricted to the disposable local project. No raw session
// identifier, credential or message is selected or sent to the browser.
import { execFileSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";

// Parallel worktrees need distinct database volumes bound to their own keys.
// Never run operator setup against an arbitrary Compose project.
const project = process.env.COMPOSE_PROJECT_NAME ?? "cookie-web-bff-owners";
if (!/^cookie-web-bff-owners(?:-[a-z0-9-]+)?$/.test(project))
  throw new Error("Expected an isolated cookie-web-bff-owners test project");

export const compose = [
  "compose",
  "-p",
  project,
  "-f",
  "deploy/docker/web-bff.compose.yaml",
  "-f",
  "deploy/docker/web-bff.live.compose.yaml",
  "-f",
  "deploy/docker/web-bff.owners.compose.yaml",
];

function sql(site, input) {
  return execFileSync(
    "docker",
    [
      ...compose,
      "exec",
      "-T",
      site ? "site-postgres" : "postgres",
      "psql",
      "-XAtqw",
      "-U",
      site ? "postgres" : "identity",
      "-d",
      site ? "web_bff_site" : "identity",
      "-v",
      "ON_ERROR_STOP=1",
    ],
    {
      input,
      stdio: ["pipe", "pipe", "ignore"],
      encoding: "utf8",
      timeout: 15000,
    },
  ).trim();
}

function uuid(value) {
  if (!/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/.test(value))
    throw new Error("Missing test UUID");
  return value;
}

export function expireAccess(account) {
  const count = sql(
    true,
    `UPDATE web_bff.sessions SET access_until = now()
    WHERE account_id = '${uuid(account)}' AND revoked_at IS NULL RETURNING 1;`,
  );
  if (count !== "1")
    throw new Error("Expected one site session before rotation");
}

export function disableSecondOwner() {
  sql(false, "SELECT provision_owner('disable', 2, 'otherowner', NULL);");
}

export async function assertErasure(account, request) {
  for (let i = 0; i < 30; i++) {
    const done = sql(
      true,
      `SELECT EXISTS (SELECT FROM web_bff.account_tombstones
      WHERE account_id='${uuid(account)}' AND deletion_request_id='${uuid(request)}')
      AND NOT EXISTS (SELECT FROM web_bff.sessions WHERE account_id='${account}')
      AND NOT EXISTS (SELECT FROM web_bff.deletion_receipts WHERE account_id='${account}');`,
    );
    if (done === "t") return;
    await sleep(500);
  }
  throw new Error(
    "Missing JetStream erasure confirmation in the site database",
  );
}
