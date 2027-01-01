import { useContext } from "react";
import { useNavigate } from "react-router";
import { useSession, type Session } from "@/entities/session";
import type { EmailAction } from "@/shared/lib/verification";
import { MailContext } from "../model/mail";
import { useCommand } from "../model/use-command";
import { domainHint, emailIssue, operationIssue } from "../model/validate";
import { Alert, EmailField, Submit } from "./fields";

export function RequestLetter({
  session,
  action,
  restricted = false,
}: {
  session: Session;
  action: EmailAction;
  restricted?: boolean;
}) {
  const { client, snapshot } = session;
  const { formKey } = useSession();
  const command = useCommand(session);
  const mailbox = useContext(MailContext);
  const navigate = useNavigate();
  return (
    <div ref={command.container}>
      <form
        method="post"
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          const email = String(
            new FormData(event.currentTarget).get("email") ?? "",
          ).trim();
          const issue = emailIssue(email, restricted);
          if (issue) return command.setIssue(issue);
          void command.run(
            () =>
              action === "signup"
                ? client.startSignup(snapshot, { email })
                : client.startPasswordReset(snapshot, { email }),
            (receipt) => {
              mailbox?.deliver({ action, receipt, email, formKey });
              void navigate("/verify-email");
            },
            (error) => operationIssue(error, "start"),
          );
        }}
      >
        <fieldset disabled={command.busy}>
          <EmailField
            issue={command.issue}
            hint={restricted ? domainHint : undefined}
          />
          <Alert issue={command.issue} />
          <Submit label="Получить код" remaining={command.remaining} />
        </fieldset>
      </form>
    </div>
  );
}
