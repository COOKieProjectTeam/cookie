import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter } from "react-router";
import { RouterProvider } from "react-router/dom";
import { OwnerPage } from "@/pages/owner";
import { startAdmin } from "./browser";
import { QueryCacheProvider } from "./query-cache";
import "./styles.css";

const root = document.getElementById("root");
if (!root) throw new Error("Missing admin application root");

const { session, close } = startAdmin();
if (import.meta.hot) import.meta.hot.dispose(close);

const router = createBrowserRouter([
  { path: "/", element: <OwnerPage session={session} /> },
  { path: "/login", element: <OwnerPage session={session} /> },
  { path: "/activate", element: <OwnerPage session={session} activation /> },
  {
    path: "*",
    element: (
      <main>
        <h1>Страница не найдена</h1>
        <a href="/">Войти в админку</a>
      </main>
    ),
  },
]);

createRoot(root).render(
  <StrictMode>
    <QueryCacheProvider cache={session.cache}>
      <RouterProvider router={router} />
    </QueryCacheProvider>
  </StrictMode>,
);
