import type { SessionClient } from "@/shared/api";

export type Account = Awaited<ReturnType<SessionClient["account"]>>;

export function AccountEmail({ account }: { account: Account }) {
  return (
    <dl>
      <dt>Подтверждённая почта</dt>
      <dd>{account.email}</dd>
    </dl>
  );
}
