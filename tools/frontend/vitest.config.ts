import { defineConfig } from "vitest/config";

export default defineConfig({
  resolve: { tsconfigPaths: true },
  test: {
    environment: "jsdom",
    include: [
      "apps/{admin,web}/src/**/*.test.{ts,tsx}",
      "packages/ui/src/**/*.test.{ts,tsx}",
    ],
  },
});
