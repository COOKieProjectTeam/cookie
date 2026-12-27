import path from "node:path";
import { defineConfig } from "@playwright/test";

const root = path.resolve(import.meta.dirname, "../..");

export default defineConfig({
  testDir: ".",
  testMatch: ["smoke.spec.ts", "account.spec.ts"],
  use: { browserName: "chromium", trace: "retain-on-failure" },
  projects: [
    { name: "mobile", use: { viewport: { width: 390, height: 844 } } },
    { name: "desktop", use: { viewport: { width: 1440, height: 900 } } },
  ],
  webServer: [
    ["apps/web/build", "client"],
    ["apps/admin", "dist"],
    ["packages/ui", "storybook-static"],
  ].map(([dir, output], index) => {
    const port = 4173 + index;
    return {
      cwd: root,
      command: `pnpm exec vite preview ${dir} --outDir ${output} --host 127.0.0.1 --port ${port} --strictPort`,
      url: `http://127.0.0.1:${port}/`,
    };
  }),
});
