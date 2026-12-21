import { reactRouter } from "@react-router/dev/vite";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig } from "vite";
import { appBoundary } from "../../tools/frontend/app-boundary.ts";

export default defineConfig({
  plugins: [appBoundary("admin"), tailwindcss(), reactRouter()],
  resolve: { tsconfigPaths: true },
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      "/v1/auth/": "http://127.0.0.1:8080",
      "/v1/notifications/": "http://127.0.0.1:8082",
      "/v1/health/":
        process.env.RITOMA_DEV_HEALTH_ORIGIN ?? "http://127.0.0.1:8084",
      "/v1/me/": process.env.RITOMA_DEV_USER_ORIGIN ?? "http://127.0.0.1:8083",
    },
  },
});
