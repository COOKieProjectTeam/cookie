import { QueryClient } from "@tanstack/react-query";
import { createMailbox } from "@/features/auth";
import { createSessionStore } from "@/entities/session";
import { createBrowserSessionClient } from "@/shared/api";
import { consumeVerificationLink } from "@/shared/lib/verification";

export function startBrowser() {
  const mailbox = createMailbox();
  const takeLetter = () => {
    const letter = consumeVerificationLink(window);
    if (letter !== undefined) mailbox.deliver(letter);
  };
  takeLetter();

  const supported =
    typeof BroadcastChannel === "function" &&
    typeof navigator.locks?.request === "function" &&
    typeof AbortSignal !== "undefined" &&
    typeof AbortSignal.timeout === "function";
  const store = createSessionStore(
    new QueryClient(),
    supported ? createBrowserSessionClient : null,
  );
  const events = new AbortController();
  const options = { signal: events.signal };
  function close() {
    events.abort();
    mailbox.discard();
    store.close();
  }
  window.addEventListener(
    "popstate",
    () => {
      takeLetter();
      store.invalidate();
    },
    { ...options, capture: true },
  );
  window.addEventListener("hashchange", takeLetter, options);
  window.addEventListener("focus", store.invalidate, options);
  document.addEventListener(
    "visibilitychange",
    () => {
      if (document.hidden) store.hide();
      else store.invalidate();
    },
    options,
  );
  window.addEventListener(
    "pagehide",
    (event) => {
      if (event.persisted) store.hide();
      else close();
    },
    options,
  );
  window.addEventListener(
    "pageshow",
    (event) => {
      if (event.persisted) store.invalidate();
    },
    options,
  );
  void store.check();
  return { store, mailbox, close };
}
