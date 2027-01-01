import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import test from "node:test";
import { ESLint } from "eslint";
import { build, normalizePath } from "vite";

const lint = new ESLint();
for (const [filePath, code, rule] of [
  [
    "apps/web/src/shared/api/session.ts",
    'export * from "../../../../../tools/frontend/browser/session";',
    null,
  ],
  [
    "apps/web/src/app/root.tsx",
    'import "../../../../tools/frontend/browser/session";',
    "ritoma/workspace-imports",
  ],
  [
    "apps/web/src/shared/api/session.ts",
    'import "../../../../../build/generated/openapi/browser";',
    "ritoma/workspace-imports",
  ],
  [
    "apps/admin/src/app/main.tsx",
    'export const entries = import.meta.glob("/src/app/query-cache.tsx");',
    null,
  ],
  [
    "apps/admin/src/app/main.tsx",
    'export const entries = import.meta.glob("/../web/src/app/query-cache.tsx");',
    "ritoma/workspace-imports",
  ],
  [
    "apps/admin/src/app/main.tsx",
    'export const entries = import.meta.glob("../../../web/src/app/query-cache.tsx", { eager: true });',
    "ritoma/workspace-imports",
  ],
  [
    "apps/web/src/app/root.tsx",
    'export const entries = import.meta.glob(["./*.tsx", "../../../admin/src/**/*.tsx"]);',
    "ritoma/workspace-imports",
  ],
  [
    "apps/admin/src/app/main.tsx",
    "export const load = (name: string) => import(`../../../web/src/app/${name}-cache.tsx`);",
    "ritoma/workspace-imports",
  ],
  [
    "apps/web/src/app/root.tsx",
    'export const entries = import.meta.glob(["./*.tsx", "!./*.test.tsx"]);',
    null,
  ],
  [
    "apps/admin/src/app/main.tsx",
    "export const load = (name: string) => import(`./${name}-cache.tsx`);",
    null,
  ],
  [
    "apps/admin/src/app/main.tsx",
    "export const lazy = () => import(`../../../web/src/app/query-cache`);",
    "ritoma/workspace-imports",
  ],
  [
    "apps/admin/src/app/main.tsx",
    'export type Props = typeof import("../../../web/src/app/query-cache").QueryCacheProvider;',
    "ritoma/workspace-imports",
  ],
  [
    "apps/admin/src/app/main.tsx",
    'import "../../../web/src/app/root";',
    "ritoma/workspace-imports",
  ],
  [
    "apps/web/src/app/root.tsx",
    'export * from "@ritoma/admin";',
    "ritoma/workspace-imports",
  ],
  [
    "packages/ui/src/test.ts",
    'import("@tanstack/react-query");',
    "ritoma/workspace-imports",
  ],
  [
    "apps/web/src/app/root.tsx",
    'import "@ritoma/ui/src/button";',
    "ritoma/workspace-imports",
  ],
  ["packages/ui/src/test.ts", 'fetch("/");', "no-restricted-globals"],
  ["packages/ui/src/test.ts", 'window.fetch("/");', "no-restricted-globals"],
  [
    "apps/admin/src/app/main.tsx",
    'import "@/../../web/src/app/root";',
    "ritoma/workspace-imports",
  ],
  ["apps/web/src/app/root.tsx", 'import "@ritoma/ui/styles.css";', null],
  ["apps/web/src/shared/api/client.ts", 'fetch("/");', null],
]) {
  test(filePath + " — " + code, async () => {
    const [result] = await lint.lintText(code, { filePath });
    assert.deepEqual(
      result.messages.map((m) => m.ruleId),
      rule ? [rule] : [],
    );
  });
}

test("Vite rejects resolved site modules even through a glob in admin", async () => {
  const root = path.resolve("apps/admin");
  const entry = normalizePath(path.join(root, "src/app/main.tsx"));
  function bundle(pattern) {
    return build({
      root,
      logLevel: "silent",
      build: { write: false },
      plugins: [
        {
          name: "test-admin-entry",
          enforce: "pre",
          load(id) {
            if (normalizePath(id) === entry)
              return `window.entries = import.meta.glob(${JSON.stringify(pattern)}, { eager: true });`;
          },
        },
      ],
    });
  }
  await bundle("./query-cache.tsx");
  await assert.rejects(
    bundle("../../../web/src/app/query-cache.tsx"),
    /Cross-application import/,
  );
});

test("Steiger detects upward and same-layer imports", () => {
  const temp = mkdtempSync(path.resolve(".fsd-test-"));
  try {
    writeFileSync(
      path.join(temp, "tsconfig.json"),
      JSON.stringify({
        extends: "../tsconfig.base.json",
        compilerOptions: { paths: { "@/*": ["./src/*"] } },
      }),
    );
    for (const [slice, content] of [
      ["features/search", 'export { value } from "@/features/save";'],
      ["features/save", "export const value = 1;"],
      ["entities/food", 'export { value } from "@/features/search";'],
    ]) {
      const dir = path.join(temp, "src", slice);
      mkdirSync(path.join(dir, "model"), { recursive: true });
      writeFileSync(
        path.join(dir, "index.ts"),
        'export { value } from "./model/value";',
      );
      writeFileSync(path.join(dir, "model", "value.ts"), content);
    }
    const cli = path.resolve("node_modules/steiger/dist/cli.mjs");
    const result = spawnSync(
      process.execPath,
      [cli, "./src", "--fail-on-warnings"],
      { cwd: temp, encoding: "utf8" },
    );
    const report = result.stdout + result.stderr;
    assert.equal(result.status, 1, report);
    assert.match(report, /Forbidden cross-import/);
    assert.match(report, /Forbidden import from higher layer/);
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
});
