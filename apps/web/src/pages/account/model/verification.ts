export type Action = "signup" | "reset" | "change";
export type Challenge = {
  action: Action;
  challengeId: string;
  code?: string;
  email?: string;
  locale?: string;
  expiresAt?: number;
  resendAt?: number;
  scope?: string;
};
export const emailCode = /^[0-9]{6}$/;

export function parseLink(
  fragment: string,
): Challenge | "invalid" | "legacy" | undefined {
  const values = new URLSearchParams(fragment.slice(1));
  if (values.has("token")) return "legacy";
  if (!["action", "challengeId", "code"].some((key) => values.has(key))) return;
  const action = values.get("action");
  const challengeId = values.get("challengeId");
  const code = values.get("code");
  if (
    (action !== "reset" && action !== "signup") ||
    !challengeId ||
    !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(challengeId) ||
    !code ||
    !emailCode.test(code) ||
    ["action", "challengeId", "code"].some(
      (key) => values.getAll(key).length !== 1,
    )
  )
    return "invalid";
  return { action, challengeId, code };
}
