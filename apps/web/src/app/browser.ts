import { QueryClient } from "@tanstack/react-query";
import { createMailbox } from "@/features/auth";
import { createSessionStore } from "@/entities/session";
import { createBrowserSessionClient } from "@/shared/api";
import { consumeVerificationLink } from "@/shared/lib/verification";

function connect(invalidate: () => void) {
  try {
    if (
      typeof BroadcastChannel === "function" &&
      typeof navigator.locks?.request === "function" &&
      typeof AbortSignal !== "undefined" &&
      typeof AbortSignal.timeout === "function"
    )
      return createBrowserSessionClient(invalidate);
  } catch (reason) {
    // Some browsing contexts expose the API but deny access to its storage.
    if (!(reason instanceof DOMException)) throw reason;
  }
}

export function startBrowser() {
  const mailbox = createMailbox();
  const takeLetter = (fromHistory = false) => {
    const letter = consumeVerificationLink(window, fromHistory);
    if (letter !== undefined) mailbox.deliver(letter);
  };
  takeLetter();

  const store = createSessionStore(new QueryClient(), connect);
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
      takeLetter(true);
      store.invalidate();
    },
    { ...options, capture: true },
  );
  window.addEventListener("hashchange", () => takeLetter(), options);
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
