import {
  Link,
  Links,
  Meta,
  Outlet,
  Scripts,
  ScrollRestoration,
  useLocation,
} from "react-router";
import { useContext, useEffect, type ReactNode } from "react";
import { SessionContext } from "@/entities/session";
import { MailContext } from "@/features/auth";
import { QueryCacheProvider } from "./query-cache";
import "./styles.css";

export function Layout({ children }: { children: ReactNode }) {
  return (
    <html lang="ru">
      <head>
        <meta charSet="utf-8" />
        <meta name="viewport" content="width=device-width, initial-scale=1" />
        <meta name="referrer" content="no-referrer" />
        <Meta />
        <Links />
      </head>
      <body>
        {children}
        <ScrollRestoration />
        <Scripts />
      </body>
    </html>
  );
}

export default function Root() {
  const store = useContext(SessionContext);
  const mailbox = useContext(MailContext);
  const { pathname } = useLocation();
  useEffect(() => {
    if (pathname !== "/verify-email") mailbox?.discard();
  }, [mailbox, pathname]);
  return (
    <QueryCacheProvider cache={store?.cache}>
      {pathname !== "/" && (
        <header>
          <Link to="/">Ritoma</Link>
        </header>
      )}
      <Outlet />
    </QueryCacheProvider>
  );
}
