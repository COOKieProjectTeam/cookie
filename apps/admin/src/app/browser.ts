import { QueryClient } from "@tanstack/react-query";
import { createOwnerSession } from "@/pages/owner";
import { createBrowserSessionClient } from "@/shared/api";

function connect() {
  const cache = new QueryClient();
  try {
    if (
      location.protocol === "https:" &&
      typeof BroadcastChannel === "function" &&
      typeof navigator.locks?.request === "function" &&
      typeof AbortSignal !== "undefined" &&
      typeof AbortSignal.timeout === "function"
    )
      return createOwnerSession(cache, createBrowserSessionClient);
  } catch (reason) {
    // Storage restrictions can block even a present browser API.
    if (!(reason instanceof DOMException)) throw reason;
  }
  return createOwnerSession(cache, null);
}

export function startAdmin() {
  const session = connect();
  const events = new AbortController();
  const options = { signal: events.signal };
  function close() {
    events.abort();
    session.close();
  }
  window.addEventListener("popstate", session.refresh, {
    ...options,
    capture: true,
  });
  window.addEventListener("focus", session.refresh, options);
  document.addEventListener(
    "visibilitychange",
    () => {
      if (document.hidden) session.hide();
      else session.refresh();
    },
    options,
  );
  window.addEventListener(
    "pagehide",
    (event) => {
      if (event.persisted) session.hide(true);
      else close();
    },
    options,
  );
  window.addEventListener(
    "pageshow",
    (event) => {
      if (event.persisted) session.refresh();
    },
    options,
  );
  session.refresh();
  return { session, close };
}
