import { startTransition, StrictMode } from "react";
import { hydrateRoot } from "react-dom/client";
import { HydratedRouter } from "react-router/dom";
import { SessionContext } from "@/entities/session";
import { MailContext } from "@/features/auth";
import { startBrowser } from "./browser";

const { store, mailbox, close } = startBrowser();
if (import.meta.hot) import.meta.hot.dispose(close);

startTransition(() => {
  hydrateRoot(
    document,
    <StrictMode>
      <SessionContext.Provider value={store}>
        <MailContext.Provider value={mailbox}>
          <HydratedRouter />
        </MailContext.Provider>
      </SessionContext.Provider>
    </StrictMode>,
  );
});
