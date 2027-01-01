import type { SessionClient } from "@/shared/api";

export function AccountEmail({
  account,
}: {
  account: Awaited<ReturnType<SessionClient["account"]>>;
}) {
  return (
    <dl>
      <dt>Подтверждённая почта</dt>
      <dd>{account.email}</dd>
    </dl>
  );
}
