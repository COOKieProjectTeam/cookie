import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter } from "react-router";
import { RouterProvider } from "react-router/dom";
import { QueryCacheProvider } from "./query-cache";
import "./styles.css";

const root = document.getElementById("root");
if (!root) throw new Error("Missing admin application root");

const router = createBrowserRouter([{ path: "/", element: <main /> }]);

createRoot(root).render(
  <StrictMode>
    <QueryCacheProvider>
      <RouterProvider router={router} />
    </QueryCacheProvider>
  </StrictMode>,
);
