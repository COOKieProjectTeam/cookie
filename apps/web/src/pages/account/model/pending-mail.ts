import {
  exclusively,
  notifyAccountChange,
  record,
  savedScope,
} from "@/shared/api";
import type { Action, Challenge } from "./verification";

type Request = {
  action: Action;
  scope: string | undefined;
  generation: string;
  sequence: number;
};
type Mailbox = {
  generation?: string;
  issued?: number;
  accepted?: number;
  revokedChanges?: number;
  pending?: Challenge;
};
const mail = record<Mailbox | Challenge>("mail");
const activationLock = "ritoma-email-change";

async function read(): Promise<Mailbox> {
  const value = await mail.read();
  if (!value) return {};
  // Older tabs saved the receipt directly.
  return "challengeId" in value ? { pending: value } : value;
}

async function commit(box: Mailbox) {
  if (box.generation || box.pending) await mail.save(box);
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

export function isChangeFor(item: Challenge | undefined, scope: string) {
  return item?.action === "change" && item.scope === scope;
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
        // The generation is lost with the mailbox on login/logout. Only a
        // successful start advances accepted, so a failed start in another
        // tab never supersedes a valid code still in flight.
        const generation = box.generation ?? crypto.randomUUID();
        const sequence = (box.issued ?? 0) + 1;
        await mail.save({ ...box, generation, issued: sequence });
        return { action, scope, generation, sequence };
      });
    return action === "change"
      ? exclusively(reserve, activationLock)
      : reserve();
  },
  finish: (request: Request, item: Challenge, current: () => boolean) =>
    exclusively(async () => {
      const box = await read();
      const { sequence, generation, action, scope } = request;
      if (
        box.generation !== generation ||
        scope !== item.scope ||
        action !== item.action ||
        sequence <= (box.accepted ?? 0) ||
        (action === "change" && sequence <= (box.revokedChanges ?? 0)) ||
        !current()
      )
        return false;
      await commit({ ...box, accepted: sequence, pending: item });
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
    invalidate: (scope: string) => void,
  ) =>
    exclusively(async () => {
      await confirm();
      invalidate(scope);
      // A storage error must not hide the one-time recovery codes.
      await clearChanges(scope).catch(() => undefined);
    }, activationLock),
};

function clearChanges(scope: string) {
  return exclusively(async () => {
    if ((await savedScope()) !== scope) return;
    const box = await read();
    // activationLock still blocks new changes. Invalidate every earlier
    // change, even if its response arrives after the recovery codes.
    box.revokedChanges = box.issued ?? 0;
    if (isChangeFor(box.pending, scope)) delete box.pending;
    await commit(box);
  });
}
