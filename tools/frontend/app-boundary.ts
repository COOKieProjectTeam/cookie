import path from "node:path";
import type { Plugin } from "vite";

// Inspect the resolved module, including imports expanded by Vite from globs.
export function appBoundary(sibling: "web" | "admin"): Plugin {
  let forbiddenRoot: string;
  return {
    name: "ritoma:app-boundary",
    enforce: "pre",
    configResolved(config) {
      forbiddenRoot = path.resolve(config.root, "..", sibling);
    },
    load(id) {
      if (!path.isAbsolute(id)) return;
      const relative = path.relative(forbiddenRoot, id);
      if (!path.isAbsolute(relative) && relative.split(path.sep)[0] !== "..") {
        this.error(`Cross-application import from apps/${sibling}: ${id}`);
      }
    },
  };
}
