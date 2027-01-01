import path from "node:path";
import eslint from "@eslint/js";
import { defineConfig, globalIgnores } from "eslint/config";
import hooks from "eslint-plugin-react-hooks";
import globals from "globals";
import ts from "typescript-eslint";

const src = [
  "apps/{web,admin}/src/**/*.{ts,tsx}",
  "packages/ui/src/**/*.{ts,tsx}",
];

// Compare resolved paths so adding another ../ cannot bypass a package boundary.
const workspaceImports = {
  meta: { type: "problem", schema: [] },
  create(context) {
    const file = context.filename;
    const root = path.resolve(
      import.meta.dirname,
      ...path
        .relative(import.meta.dirname, file)
        .split(path.sep)
        .slice(0, 2),
    );
    const ui = root === path.join(import.meta.dirname, "packages/ui");
    function check(node, source = node.source, glob = false) {
      const specifier =
        source.type === "TemplateLiteral"
          ? source.quasis.map((part) => part.value.cooked).join("*")
          : source.value;
      if (typeof specifier !== "string") return;
      if (
        specifier.startsWith(".") ||
        path.isAbsolute(specifier) ||
        specifier.startsWith("@/")
      ) {
        // Vite resolves a leading slash in a glob from the application root.
        const target =
          glob && specifier.startsWith("/")
            ? path.resolve(root, "." + specifier)
            : specifier.startsWith("@/")
              ? path.resolve(root, "src", specifier.slice(2))
              : path.resolve(path.dirname(file), specifier);
        const relative = path.relative(root, target);
        if (
          !ui &&
          !glob &&
          file.startsWith(path.join(root, "src", "shared", "api") + path.sep) &&
          target.replace(/\.ts$/, "") ===
            path.join(
              import.meta.dirname,
              "tools",
              "frontend",
              "browser",
              "session",
            )
        )
          return;
        if (!path.isAbsolute(relative) && relative.split(path.sep)[0] !== "..")
          return;
      } else if (
        !/^@ritoma\/(web|admin)(\/|$)/.test(specifier) &&
        !/^@ritoma\/ui\/src(\/|$)/.test(specifier) &&
        !(
          ui &&
          /^(?:@tanstack\/react-query|react-router(?:-dom)?)(?:$|\/)/.test(
            specifier,
          )
        )
      ) {
        return;
      }
      context.report({
        node,
        message:
          "Keep application code private. Consume the UI kit through its public exports.",
      });
    }
    return {
      ImportDeclaration: check,
      ExportAllDeclaration: check,
      ExportNamedDeclaration(node) {
        if (node.source) check(node);
      },
      ImportExpression: check,
      TSImportType: check,
      CallExpression(node) {
        const callee = node.callee;
        if (
          callee.type !== "MemberExpression" ||
          callee.object.type !== "MetaProperty" ||
          callee.object.meta.name !== "import" ||
          callee.property.name !== "glob"
        )
          return;
        const argument = node.arguments[0];
        if (!argument) return;
        const patterns =
          argument.type === "ArrayExpression" ? argument.elements : [argument];
        for (const pattern of patterns) {
          if (pattern) check(pattern, pattern, true);
        }
      },
    };
  },
};

export default defineConfig(
  globalIgnores([
    "**/build/**",
    "**/dist/**",
    "**/.react-router/**",
    "**/storybook-static/**",
    "**/test-results/**",
  ]),
  {
    files: ["**/*.{ts,tsx,mjs,js}"],
    extends: [eslint.configs.recommended, ...ts.configs.recommended],
    languageOptions: { globals: globals.node },
    rules: { "no-console": "error" },
  },
  {
    files: src,
    plugins: {
      ritoma: { rules: { "workspace-imports": workspaceImports } },
      "react-hooks": hooks,
    },
    languageOptions: { globals: globals.browser },
    rules: {
      "react-hooks/rules-of-hooks": "error",
      "react-hooks/exhaustive-deps": "error",
      "ritoma/workspace-imports": "error",
    },
  },
  {
    files: src,
    ignores: ["apps/{web,admin}/src/shared/api/**"],
    rules: {
      "no-restricted-globals": [
        "error",
        {
          globals: [
            { name: "fetch", message: "Keep HTTP transport in shared/api." },
          ],
          checkGlobalObject: true,
        },
      ],
    },
  },
);
