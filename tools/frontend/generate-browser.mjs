import { execFileSync } from "node:child_process";
import { resolve } from "node:path";

// Use the pinned wrapper on both platforms. Keep generator output outside source control.
const cwd = resolve(import.meta.dirname, "../..");
const task = "generateTypeScriptBrowserClient";
const options = { cwd, stdio: "inherit" };
if (process.platform === "win32") {
  execFileSync("cmd.exe", ["/d", "/c", "gradlew.bat", task], options);
} else {
  execFileSync("./gradlew", [task], options);
}
