import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { useSession, type Session } from "@/entities/session";
import { failureOf, type Failure, type Snapshot } from "@/shared/api";
import { useSecondsLeft } from "@/shared/lib/countdown";
import type { Issue } from "./validate";

export function useCommand(
  { store, snapshot }: Session,
  {
    operation,
    ready = true,
    keepOnConflict = false,
    onUnknown,
  }: {
    operation?: "logout";
    ready?: boolean;
    keepOnConflict?: boolean;
    onUnknown?: (() => void) | undefined;
  } = {},
) {
  const { status } = useSession();
  const active = useRef(false);
  const lock = useRef(false);
  const [busy, setBusy] = useState(false);
  const [issue, setIssue] = useState<Issue>();
  const [retryAt, setRetryAt] = useState(0);
  const [resendAt, setResendAt] = useState(0);
  const remaining = useSecondsLeft(retryAt);
  const resendRemaining = useSecondsLeft(resendAt);
  const container = useRef<HTMLDivElement>(null);

  useLayoutEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
    };
  }, []);

  useEffect(() => {
    if (!issue || busy || !ready || status !== "ready") return;
    const field =
      issue.field &&
      container.current?.querySelector<HTMLInputElement>(
        `[name="${issue.field}"]`,
      );
    (
      field || container.current?.querySelector<HTMLElement>('[role="alert"]')
    )?.focus();
  }, [busy, issue, ready, status]);

  async function run<T>(
    send: () => Promise<T>,
    done: (value: T) => Snapshot | void,
    rejected: (error: Failure) => Issue,
    resend = false,
  ) {
    if (lock.current || (resend ? resendAt : retryAt) > Date.now()) return;
    lock.current = true;
    setBusy(true);
    setIssue(undefined);
    try {
      // Reconciliation may immediately replace this form with a guest page.
      // Hand off only the unknown outcome, never the submitted credentials.
      await store.execute(
        snapshot,
        async () => {
          try {
            return await send();
          } catch (reason) {
            const failure = failureOf(reason);
            if (active.current && (!failure.status || failure.status >= 500))
              onUnknown?.();
            throw reason;
          }
        },
        (value) => {
          if (active.current) return done(value);
        },
        operation,
        keepOnConflict,
      );
    } catch (reason) {
      if (!active.current) return;
      const error = failureOf(reason);
      if (resend) setResendAt(error.retryAt);
      else setRetryAt(error.retryAt);
      setIssue(rejected(error));
    } finally {
      lock.current = false;
      if (active.current) setBusy(false);
    }
  }

  return { container, busy, issue, setIssue, run, remaining, resendRemaining };
}
