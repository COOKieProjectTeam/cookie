export type EmailAction = "signup" | "reset";

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;

export function parseVerificationLink(hash: string) {
  const params = new URLSearchParams(hash.slice(1));
  const action = params.get("action");
  const challengeId = params.get("challengeId");
  const code = params.get("code");
  if (
    params.size !== 3 ||
    (action !== "signup" && action !== "reset") ||
    !challengeId ||
    !uuid.test(challengeId) ||
    !code ||
    !/^[0-9]{6}$/.test(code)
  )
    return null;
  return { action, challengeId, code } as const;
}

// Run before the router sees the address, including same-document navigation.
export function consumeVerificationLink(
  { location, history }: Window,
  fromHistory = false,
) {
  if (location.pathname.toLowerCase().replace(/\/$/, "") !== "/verify-email")
    return;
  if (!(location.hash || location.search || location.href.endsWith("#")))
    return fromHistory ? null : undefined;
  const link = parseVerificationLink(location.hash);
  history.replaceState(history.state, "", location.pathname);
  return link;
}
