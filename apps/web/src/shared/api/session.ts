import type {
  AccountDeletionRequest,
  EmailLoginRequest,
  TokenPair,
} from "@ritoma/public-client";
import { ApiFailure, client } from "./transport";
import { exclusively, record } from "./vault";

// An opaque per-login scope, independent of user IDs and bearer credentials.
// Scope changes invalidate outstanding requests, forms and query caches.
type Session = {
  scope: string;
  tokens: TokenPair;
  renewAt: number;
  expiresAt: number;
  pendingKey?: string;
  retryAt?: number;
};
type Deletion = { scope: string; key: string; secret: string };
type RetryLogout = { refreshToken: string; retryAt: number; expiresAt: number };
const active = record<Session>("session");
const deletion = record<Deletion | Deletion[]>("deletion");
const pendingLogouts = record<RetryLogout[]>("signouts");
const channelName = "ritoma-account-changed";
let messages: BroadcastChannel | undefined;
export const notifyAccountChange = () => messages?.postMessage(null);
export function observeSession(onChange: () => void) {
  messages = new BroadcastChannel(channelName);
  messages.onmessage = onChange;
  window.addEventListener(channelName, onChange);
  window.addEventListener("pageshow", onChange);
  document.addEventListener("visibilitychange", onChange);
  return () => {
    messages?.close();
    messages = undefined;
    window.removeEventListener(channelName, onChange);
    window.removeEventListener("pageshow", onChange);
    document.removeEventListener("visibilitychange", onChange);
  };
}

export async function savedScope() {
  return (await active.read())?.scope;
}
async function receipts(): Promise<Deletion[]> {
  const saved = await deletion.read();
  // Older clients saved one receipt in the same encrypted record.
  return Array.isArray(saved) ? saved : saved ? [saved] : [];
}

async function saveReceipts(items: Deletion[], remove: string[] = []) {
  if (items.length) await deletion.save(items, remove);
  else await deletion.clear(remove);
}

export async function receiptOwnersFor(scope: string | undefined) {
  return (await receipts())
    .filter((item) => !scope || item.scope === scope)
    .map((item) => item.scope);
}

const saveTokens = async (scope: string, pair: TokenPair, initial = false) => {
  const {
    accessToken,
    refreshToken,
    accessTokenExpiresIn,
    refreshTokenExpiresIn,
  } = pair;
  if (!accessToken || !refreshToken || !(accessTokenExpiresIn > 0))
    throw new Error("Missing session credentials");
  await active.save(
    {
      scope,
      tokens: {
        accessToken,
        refreshToken,
        accessTokenExpiresIn,
        refreshTokenExpiresIn,
      },
      renewAt: Date.now() + accessTokenExpiresIn * 1000 - 15000,
      expiresAt: Date.now() + refreshTokenExpiresIn * 1000,
    },
    initial ? ["mail"] : [],
  );
};
export function login(emailLoginRequest: EmailLoginRequest) {
  return exclusively(async () => {
    if (await active.read()) throw new ApiFailure(409, "ALREADY_SIGNED_IN");
    const pair = await client().auth.loginWithEmail({ emailLoginRequest });
    const scope = crypto.randomUUID();
    await saveTokens(scope, pair, true);
    notifyAccountChange();
    return scope;
  });
}

async function current(scope: string) {
  const session = await active.read();
  if (!session || session.scope !== scope)
    throw new ApiFailure(401, "EXPIRED_SESSION");
  return session;
}
async function freshToken(scope: string, invalid?: string) {
  const session = await current(scope);
  if (
    !session.pendingKey &&
    session.renewAt > Date.now() &&
    session.tokens.accessToken !== invalid
  )
    return session.tokens.accessToken;
  if (session.retryAt && session.retryAt > Date.now())
    throw new ApiFailure(
      429,
      "WAIT",
      Math.ceil((session.retryAt - Date.now()) / 1000),
    );
  const idempotencyKey = session.pendingKey ?? crypto.randomUUID();
  // Persist the exact predecessor/key pair before I/O, including the first rotation.
  await active.save({ ...session, pendingKey: idempotencyKey });
  try {
    const pair = await client().auth.refreshSession({
      idempotencyKey,
      refreshTokenRequest: { refreshToken: session.tokens.refreshToken },
    });
    await saveTokens(scope, pair);
    return pair.accessToken;
  } catch (error) {
    if (error instanceof ApiFailure && error.status === 401) {
      await active.clear(["mail"]);
      notifyAccountChange();
      window.dispatchEvent(new Event(channelName));
      throw new ApiFailure(401, "EXPIRED_SESSION");
    }
    if (error instanceof ApiFailure && error.retryAfter > 0) {
      await active.save({
        ...session,
        pendingKey: idempotencyKey,
        retryAt: Date.now() + error.retryAfter * 1000,
      });
    }
    throw error;
  }
}
type Operation<T> = (api: ReturnType<typeof client>) => Promise<T>;
export async function signed<T>(
  scope: string,
  operation: Operation<T>,
  readOnly = false,
) {
  const token = await exclusively(() => freshToken(scope));
  let value: T;
  try {
    value = await operation(client(token));
  } catch (error) {
    if (
      !(error instanceof ApiFailure) ||
      error.status !== 401 ||
      error.code === "SECOND_FACTOR_REQUIRED"
    )
      throw error;
    if (!readOnly) {
      // A mutation may have succeeded. Refresh expired credentials only for the next explicit submit.
      if (error.code === "INVALID_ACCESS_TOKEN")
        await exclusively(() => freshToken(scope, token));
      throw error;
    }
    const next = await exclusively(() => freshToken(scope, token));
    value = await operation(client(next));
  }
  await current(scope);
  return value;
}
export function forgetSession(scope: string) {
  return exclusively(async () => {
    await current(scope);
    await active.clear(["mail"]);
    notifyAccountChange();
  });
}

async function drainLogouts() {
  const queue = await pendingLogouts.read();
  if (!queue?.length) return true;
  const retained: RetryLogout[] = [];
  for (const item of queue) {
    if (item.expiresAt <= Date.now()) continue;
    if (item.retryAt > Date.now()) {
      retained.push(item);
      continue;
    }
    try {
      await client().auth.logout({
        refreshTokenRequest: { refreshToken: item.refreshToken },
      });
    } catch (error) {
      if (error instanceof ApiFailure && [400, 401].includes(error.status))
        continue;
      const seconds = error instanceof ApiFailure ? error.retryAfter : 0;
      retained.push({
        ...item,
        retryAt: Date.now() + Math.max(seconds, 5) * 1000,
      });
    }
  }
  // Merge sign-outs added while the network was pending. Never hold the
  // session lock while draining a different user's sign-out queue.
  return exclusively(async () => {
    const processing = new Set(queue.map((item) => item.refreshToken));
    const other = ((await pendingLogouts.read()) ?? []).filter(
      (item) => !processing.has(item.refreshToken),
    );
    const next = [...retained, ...other];
    if (next.length) await pendingLogouts.save(next);
    else await pendingLogouts.clear();
    return !next.length;
  });
}
export function retrySignOuts() {
  return exclusively(drainLogouts, "ritoma-signout-delivery");
}
export async function logout(scope: string) {
  await exclusively(async () => {
    const session = await current(scope);
    const queue = (await pendingLogouts.read()) ?? [];
    await pendingLogouts.save(
      [
        ...queue,
        {
          refreshToken: session.tokens.refreshToken,
          retryAt: 0,
          expiresAt: session.expiresAt,
        },
      ],
      ["session", "mail"],
    );
    notifyAccountChange();
  });
}

async function findReceipt(scope: string | undefined, owner: string) {
  if ((scope && scope !== owner) || (await savedScope()) !== scope)
    throw new ApiFailure(404, "NO_RECEIPT");
  const item = (await receipts()).find((entry) => entry.scope === owner);
  if (!item) throw new ApiFailure(404, "NO_RECEIPT");
  return item;
}

export async function checkDeletion(scope: string | undefined, owner: string) {
  const item = await exclusively(() => findReceipt(scope, owner));
  try {
    const status = await client().access.getAccountDeletionStatus({
      deletionStatusLookup: { statusSecret: item.secret },
    });
    // Re-check the session and selected receipt together after network I/O.
    return await exclusively(async () => {
      if ((await findReceipt(scope, owner)).key !== item.key)
        throw new ApiFailure(404, "NO_RECEIPT");
      if (scope) {
        await active.clear(["mail"]);
        notifyAccountChange();
      }
      return status;
    });
  } catch (error) {
    if (error instanceof ApiFailure && error.status === 404)
      throw new ApiFailure(404, "NO_RECEIPT");
    throw error;
  }
}
export function clearReceipt(scope: string | undefined, owner: string) {
  return exclusively(async () => {
    if ((scope && scope !== owner) || (await savedScope()) !== scope) return;
    await saveReceipts(
      (await receipts()).filter((item) => item.scope !== owner),
    );
    notifyAccountChange();
  });
}
export async function requestDeletion(
  scope: string,
  proof: AccountDeletionRequest,
) {
  return exclusively(async () => {
    const api = client(await freshToken(scope));
    const items = await receipts();
    const previous = items.find((item) => item.scope === scope);
    const item = previous ?? {
      scope,
      key: crypto.randomUUID(),
      secret: btoa(
        String.fromCharCode(...crypto.getRandomValues(new Uint8Array(32))),
      )
        .replaceAll("+", "-")
        .replaceAll("/", "_")
        .replaceAll("=", ""),
    };
    // Append unconfirmed requests without hiding a previous user's receipt.
    if (!previous) await saveReceipts([...items, item]);
    try {
      const receipt = await api.auth.requestAccountDeletion({
        idempotencyKey: item.key,
        accountDeletionRequest: { ...proof, statusSecret: item.secret },
      });
      const others = items.filter((entry) => entry.scope !== scope);
      await saveReceipts(
        receipt.statusAvailable === false ? others : [item, ...others],
        ["session", "mail"],
      );
      notifyAccountChange();
      return receipt;
    } catch (error) {
      // Undo only definite rejections of the very first submission.
      if (
        !previous &&
        error instanceof ApiFailure &&
        [400, 401, 413].includes(error.status)
      ) {
        await saveReceipts(items);
      }
      throw error;
    }
  });
}
