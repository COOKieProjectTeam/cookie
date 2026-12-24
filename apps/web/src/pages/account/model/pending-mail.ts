import {
  exclusively,
  notifyAccountChange,
  record,
  savedScope,
} from "@/shared/api";
import type { Action, Challenge } from "./verification";

type Request = { action: Action; scope: string | undefined; id: string };
type Receipt = Challenge & { requestId?: string };
type Mailbox = { request?: Request; pending?: Receipt };
const mail = record<Mailbox | Challenge>("mail");
const activationLock = "ritoma-email-change";

async function read(): Promise<Mailbox> {
  const value = await mail.read();
  if (!value) return {};
  // Older tabs saved the receipt directly.
  return "challengeId" in value ? { pending: value } : value;
}

async function commit(box: Mailbox) {
  if (box.request || box.pending) await mail.save(box);
  else await mail.clear();
  notifyAccountChange();
}

export function sameRequest(item: Challenge | undefined, expected: Challenge) {
  return (
    item?.challengeId === expected.challengeId &&
    item.scope === expected.scope &&
    item.action === expected.action
  );
}

export type EmailChanges = {
  scope: string;
  requestId: string | undefined;
  challengeId: string | undefined;
};

export function invalidated(item: Receipt | undefined, before: EmailChanges) {
  return (
    item?.action === "change" &&
    item.scope === before.scope &&
    (item.challengeId === before.challengeId ||
      (item.requestId !== undefined && item.requestId === before.requestId))
  );
}

export const pendingMail = {
  read: () => exclusively(async () => (await read()).pending),

  // Block new change starts during activation. Release both locks before
  // waiting for an email response so other tabs can supersede the request.
  begin: (
    action: Action,
    scope: string | undefined,
    current: () => boolean,
  ) => {
    const reserve = () =>
      exclusively(async () => {
        const box = await read();
        if ((await savedScope()) !== scope || !current()) return;
        const request = { action, scope, id: crypto.randomUUID() };
        await mail.save({ ...box, request });
        return request.id;
      });
    return action === "change"
      ? exclusively(reserve, activationLock)
      : reserve();
  },
  finish: (requestId: string, item: Challenge, current: () => boolean) =>
    exclusively(async () => {
      const { request } = await read();
      if (
        request?.id !== requestId ||
        request.scope !== item.scope ||
        !current()
      )
        return false;
      await commit({ pending: { ...item, requestId } });
      return true;
    }),
  clearIf: (expected: Challenge) =>
    exclusively(async () => {
      const box = await read();
      if (!sameRequest(box.pending, expected)) return;
      delete box.pending;
      await commit(box);
    }),

  // 2FA activation revokes earlier changes, including requests whose receipt
  // arrives during confirmation. Leave later requests and password resets alone.
  activate: (
    scope: string,
    confirm: () => Promise<void>,
    invalidate: (before: EmailChanges) => void,
  ) =>
    exclusively(async () => {
      const before = await changesBeforeActivation(scope);
      await confirm();
      invalidate(before);
      // A storage error must not hide the one-time recovery codes.
      await clearChanges(before).catch(() => undefined);
    }, activationLock),
};

function changesBeforeActivation(scope: string): Promise<EmailChanges> {
  return exclusively(async () => {
    const { pending, request } = await read();
    return {
      scope,
      requestId:
        request?.action === "change" && request.scope === scope
          ? request.id
          : undefined,
      challengeId:
        pending?.action === "change" && pending.scope === scope
          ? pending.challengeId
          : undefined,
    };
  });
}

function clearChanges(before: EmailChanges) {
  return exclusively(async () => {
    const box = await read();
    const revoke =
      box.request?.action === "change" &&
      box.request.scope === before.scope &&
      box.request.id === before.requestId;
    const discard = invalidated(box.pending, before);
    if (!revoke && !discard) return;
    if (revoke) delete box.request;
    if (discard) delete box.pending;
    await commit(box);
  });
}
