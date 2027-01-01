import { failureMessage, type Failure } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";

export function ReadError({
  error,
  retry,
  subject,
}: {
  error: Failure;
  retry: () => void;
  subject: string;
}) {
  const remaining = useSecondsLeft(error.retryAt);
  return (
    <>
      <p role="alert">
        Не удалось загрузить {subject}. {failureMessage(error)}
      </p>
      <button type="button" onClick={retry} disabled={remaining > 0}>
        Повторить{remaining ? ` через ${remaining} с` : ""}
      </button>
    </>
  );
}
