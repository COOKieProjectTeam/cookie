import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig } from "vite";
import { appBoundary } from "../../tools/frontend/app-boundary.ts";

export default defineConfig({
  plugins: [appBoundary("web"), tailwindcss(), react()],
  resolve: { tsconfigPaths: true },
  server: { port: 5174, strictPort: true },
});
