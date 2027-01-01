import { createContext, useContext, useLayoutEffect, useState } from "react";
import type { Receipt } from "@/shared/api";
import type {
  EmailAction,
  parseVerificationLink,
} from "@/shared/lib/verification";

export type Letter =
  | NonNullable<ReturnType<typeof parseVerificationLink>>
  | {
      action: EmailAction;
      email: string;
      receipt: Receipt;
      formKey: number;
    };

type Delivery = { letter: Letter | null };

// A single hand-off before hydration or between the request and verify routes.
// Once delivered, only the mounted form holds the letter.
export function createMailbox() {
  let pending: Delivery | undefined;
  let receiver: ((message: Delivery) => void) | undefined;
  return {
    deliver(letter: Letter | null) {
      if (receiver) receiver({ letter });
      else pending = { letter };
    },
    discard() {
      pending = undefined;
    },
    listen(receive: (message: Delivery) => void) {
      receiver = receive;
      if (pending) receive(pending);
      pending = undefined;
      return () => {
        receiver = undefined;
      };
    },
  };
}

export const MailContext = createContext<ReturnType<
  typeof createMailbox
> | null>(null);

export function useLetter(formKey: number) {
  const box = useContext(MailContext);
  const [delivery, setDelivery] = useState<{
    letter: Letter | null;
    version: number;
  }>();
  useLayoutEffect(
    () =>
      box?.listen(({ letter }) => {
        setDelivery((previous) => ({
          letter:
            letter && "formKey" in letter && letter.formKey !== formKey
              ? null
              : letter,
          version: (previous?.version ?? 0) + 1,
        }));
      }),
    [box, formKey],
  );
  return delivery;
}
