import { useNavigate } from "react-router";
import type { Session } from "@/entities/session";
import { failureMessage } from "@/shared/api";
import { useCommand } from "../model/use-command";
import { Alert, Submit } from "./fields";

export function LogoutForm({
  session,
  onLogout,
}: {
  session: Session;
  onLogout?: () => void;
}) {
  const navigate = useNavigate();
  const command = useCommand(session, { operation: "logout" });
  return (
    <div ref={command.container}>
      <form
        method="post"
        onSubmit={(event) => {
          event.preventDefault();
          void command.run(
            () => session.client.logout(session.snapshot),
            (confirmed) => {
              onLogout?.();
              void navigate("/", { replace: true });
              return confirmed;
            },
            (error) => ({ message: failureMessage(error) }),
          );
        }}
      >
        <fieldset disabled={command.busy}>
          <Alert issue={command.issue} />
          <Submit label="Выйти" remaining={command.remaining} />
        </fieldset>
      </form>
    </div>
  );
}
