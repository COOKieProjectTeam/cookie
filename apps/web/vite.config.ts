import { reactRouter } from "@react-router/dev/vite";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig } from "vite";
import { appBoundary } from "../../tools/frontend/app-boundary.ts";

export default defineConfig({
  plugins: [appBoundary("admin"), tailwindcss(), reactRouter()],
  resolve: { tsconfigPaths: true },
  server: { port: 5173, strictPort: true },
});
